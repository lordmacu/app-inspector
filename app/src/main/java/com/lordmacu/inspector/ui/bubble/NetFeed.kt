package com.lordmacu.inspector.ui.bubble

import android.util.Log
import com.lordmacu.inspector.net.ChunkReorder
import com.lordmacu.inspector.net.ConnectionAssembler
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetChunk
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.WsMessage
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal const val NET_WINDOW = 500
internal const val NET_MAX_BYTES = 32L * 1024 * 1024
internal const val NET_MAX_CONNS = 200
/** Inactividad (en tiempo de ganchos) tras la que se cierra una conexión: >= 10 min para no destruir HTTP/2 vivo. */
internal const val NET_IDLE_NS = 600_000_000_000L
internal const val WS_MAX_MESSAGES = 500
/** Base de los ids de streams gRPC abiertos (API `net`): lejos de la secuencia normal. */
internal const val OPEN_ID_BASE = 1L shl 50
/** Ventana de reordenado por `ts` del agente (HEADERS/DATA de h2 escritos desde hilos distintos). */
internal const val NET_REORDER_NS = 50_000_000L
/** Inactividad (reloj de pared) tras la que se suelta lo retenido por el reordenado. */
private const val NET_REORDER_IDLE_MS = 100L
private const val NET_PAGE = 100
private const val NET_POLL_MS = 300L
private const val IV_PAGE = 200

/**
 * Fila inmutable de la lista Red. [ws]/[tls]/[encrypted] van horneados (nada se lee del estado vivo). Una conexión
 * WebSocket es UNA fila con sus mensajes en [wsMessages]; el tráfico cifrado sin decodificar es una fila por conexión.
 */
internal class NetEntry(
    val id: Long,
    val connId: Long,
    val item: NetItem,
    val tls: Boolean,
    val ws: Boolean = false,
    val encrypted: Boolean = false,
    val cut: Boolean = false,
    val wsMessages: List<WsMessage> = emptyList(),
    val bytesIn: Long = 0,
    val bytesOut: Long = 0,
    /** `host:port` de la conexión (de `net.conn`), o null si no llegó. */
    val peer: String? = null,
) {
    /** Estimación de memoria retenida. */
    val size: Long = when (item) {
        is HttpExchange -> item.reqBody.size.toLong() + item.respBody.size + 512
        is RawChunk -> item.bytes.size.toLong() + 64
        is WsMessage -> 64L
    } + wsMessages.sumOf { it.bytes.size.toLong() + (it.text?.length ?: 0) + 64 }

    fun copy(
        item: NetItem = this.item, ws: Boolean = this.ws, wsMessages: List<WsMessage> = this.wsMessages,
        bytesIn: Long = this.bytesIn, bytesOut: Long = this.bytesOut,
    ) = NetEntry(id, connId, item, tls, ws, encrypted, cut, wsMessages, bytesIn, bytesOut, peer)
}

internal interface NetAssembler {
    fun feed(chunk: NetChunk): List<NetItem>
    fun close(connId: Long): List<NetItem>
    /** Streams gRPC aún abiertos como truncados (solo API de consulta). */
    fun flushOpenGrpc(): List<NetItem> = emptyList()
    /** IV_EVENT 3: la regla [ruleId] sirvió la conexión [connId] (marca "modificada" de la próxima respuesta). */
    fun onIvServed(connId: Long, ruleId: Int) {}
}

internal class RealAssembler : NetAssembler {
    private val a = ConnectionAssembler()
    override fun feed(chunk: NetChunk) = a.feed(chunk)
    override fun close(connId: Long) = a.close(connId)
    override fun flushOpenGrpc() = a.flushOpenGrpc()
    override fun onIvServed(connId: Long, ruleId: Int) = a.onIvServed(connId, ruleId)
}

/** ¿Los bytes empiezan con una cabecera de registro TLS (tipos 0x14-0x17, versión 3.0-3.4)? */
internal fun looksLikeTlsRecord(b: ByteArray): Boolean =
    b.size >= 3 && (b[0].toInt() and 0xFF) in 0x14..0x17 && b[1].toInt() == 3 && (b[2].toInt() and 0xFF) <= 4

/**
 * Lógica pura de la pestaña Red: recibe filas de ganchos en orden, las pasa por un reensamblador propio y conserva
 * una ventana acotada por conteo ([window]) y por bytes ([maxBytes]). Cierra conexiones inactivas (> [idleNs] en
 * tiempo de ganchos) y limita las abiertas a [maxConns] (LRU), emitiendo lo pendiente como cortado.
 */
internal class NetState(
    private val assembler: NetAssembler = RealAssembler(),
    private val window: Int = NET_WINDOW,
    private val maxBytes: Long = NET_MAX_BYTES,
    /** Tope de bytes con lo retenido incluido: al pasarlo cae lo más viejo aunque esté fijado/casado. */
    private val keepMaxBytes: Long = 2 * maxBytes,
    private val maxConns: Int = NET_MAX_CONNS,
    private val idleNs: Long = NET_IDLE_NS,
    reorderNs: Long = NET_REORDER_NS,
    /** Filas que no se evictan por la ventana/bytes: fijadas (`net pin`) o que casan una regla `net capture-rule`. */
    private val keep: (NetEntry) -> Boolean = { false },
    private val warn: (String) -> Unit = { msg -> runCatching { Log.w("Inspector", msg) } },
) {
    private class ConnInfo(var lastTs: Long, val tls: Boolean, val encrypted: Boolean)

    private val conns = LinkedHashMap<Long, ConnInfo>(16, 0.75f, true)
    private val list = ArrayList<NetEntry>()
    private val wsEntry = HashMap<Long, Long>()
    private val encEntry = HashMap<Long, Long>()
    private val warned = HashSet<Int>()
    /** Destinos por conexión (`net.conn`), acotados: llegan antes que el tráfico de esa conexión. */
    private val peers = object : LinkedHashMap<Long, HookToNetChunk.Conn>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, HookToNetChunk.Conn>?) = size > 4 * maxConns
    }
    private var nextId = 1L
    private var now = 0L
    private val reorder = ChunkReorder<HookToNetChunk.Mapped>(reorderNs, { it.chunk.ts }, { it.chunk.connId })

    /** Fragmentos retenidos por el reordenado. */
    val held get() = reorder.pending

    /** Suelta lo retenido (el flujo se quedó quieto); true si cambió la lista. */
    fun flushIdle(): Boolean {
        var changed = false
        for (m in reorder.flush()) changed = process(m) or changed
        if (changed) { evict(); entries = list.toList() }
        return changed
    }

    @Volatile var entries: List<NetEntry> = emptyList()
        private set

    val openConnections get() = conns.size

    /**
     * Añade los streams gRPC aún abiertos (cut) en su sitio por hora de inicio, no al final: `net` y el MCP se quedan con las
     * más nuevas, y un stream abierto hace rato no les quita sitio. Solo la llama la API `net`, no el feed de la burbuja.
     */
    fun flushOpenGrpc() {
        val items = try { assembler.flushOpenGrpc() } catch (e: Exception) { emptyList() }
        val used = HashSet<Long>()
        for (i in items) {
            if (i !is HttpExchange) { addItems(listOf(i), conns[i.connId]?.tls ?: false, cut = true); continue }
            // id estable por stream (conexión + id de stream HTTP/2, único en la conexión), fuera de la secuencia: si no, el
            // siguiente intercambio que termine le quita el id y `net-get <id>` devuelve otra petición. Positivo y < 2^53.
            var id = OPEN_ID_BASE + Math.floorMod(i.connId * 1_000_003L + (if (i.streamId != 0) i.streamId.toLong() else i.startTs), OPEN_ID_BASE)
            // colisión del hash (improbable): el siguiente libre
            while (!used.add(id)) id = OPEN_ID_BASE + Math.floorMod(id + 1 - OPEN_ID_BASE, OPEN_ID_BASE)
            val at = list.indexOfLast { timeOf(it) <= i.startTs } + 1
            list.add(at, NetEntry(id, i.connId, i, conns[i.connId]?.tls ?: false, cut = true, peer = peer(i.connId)))
        }
        if (items.isNotEmpty()) { evict(); entries = list.toList() }
    }

    /** Respuesta falsa servida por una regla de red (IV_EVENT 3): hay que llamarlo antes de ingerir los bytes servidos. */
    fun ivServed(connId: Long, ruleId: Int) = assembler.onIvServed(connId, ruleId)

    /** Procesa [rows]; devuelve true si cambió la lista. Nunca lanza: un fallo de decodificación cierra esa conexión. */
    fun ingest(rows: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>): Boolean {
        var changed = false
        for (r in rows) {
            val def = defs[r.hook.hookId]
            if (def != null && def.category == HookToNetChunk.CATEGORY && !HookToNetChunk.recognizes(def) && warned.add(def.hookId)) {
                warn("red: gancho net no reconocido '${def.name}' (#${def.hookId}); se ignora")
            }
            HookToNetChunk.conn(r.hook, def)?.let { peers[it.connId] = it; continue }
            val m = try { HookToNetChunk.map(r.hook, def, peers[r.hook.objId]) } catch (e: Exception) { null } ?: continue
            for (x in reorder.offer(m)) changed = process(x) or changed
        }
        changed = expire() or changed
        if (changed) { evict(); entries = list.toList() }
        return changed
    }

    private fun process(m: HookToNetChunk.Mapped): Boolean {
        if (m.chunk.ts > now) now = m.chunk.ts
        return handle(m)
    }

    private fun handle(m: HookToNetChunk.Mapped): Boolean {
        val c = m.chunk
        var info = conns[c.connId]
        var changed = false
        if (info == null) {
            val enc = !c.tls && !m.datagram && looksLikeTlsRecord(c.bytes)
            info = ConnInfo(c.ts, c.tls || peers[c.connId]?.tls == true, enc)
            conns[c.connId] = info
            if (conns.size > maxConns) changed = closeConn(conns.keys.first())
        } else if (c.ts > info.lastTs) info.lastTs = c.ts
        if (info.encrypted) return addEncrypted(c, info) or changed

        val items = ArrayList<NetItem>()
        val cut = m.truncated   // H1 con Content-Length se resincroniza; si no, la conexión pasa a crudo. La fila se marca "cortado"
        try {
            items += assembler.feed(c)
        } catch (e: Exception) {
            warn("red: fallo decodificando conexión ${c.connId}: $e")
            runCatching { assembler.close(c.connId) }
            conns.remove(c.connId); wsEntry.remove(c.connId)
        }
        return addItems(items, info.tls, cut) or changed
    }

    private fun peer(connId: Long): String? = peers[connId]?.label

    private fun addEncrypted(c: NetChunk, info: ConnInfo): Boolean {
        val id = encEntry[c.connId]
        val idx = if (id == null) -1 else list.indexOfLast { it.id == id }
        val inB = if (c.outgoing) 0L else c.bytes.size.toLong()
        val outB = if (c.outgoing) c.bytes.size.toLong() else 0L
        if (idx >= 0) {
            val e = list[idx]
            list[idx] = e.copy(bytesIn = e.bytesIn + inB, bytesOut = e.bytesOut + outB)
        } else {
            val nid = nextId++
            encEntry[c.connId] = nid
            list += NetEntry(nid, c.connId, RawChunk(c.connId, c.outgoing, c.bytes, c.ts), info.tls, encrypted = true,
                bytesIn = inB, bytesOut = outB, peer = peer(c.connId))
        }
        return true
    }

    private fun addItems(items: List<NetItem>, tls: Boolean, cut: Boolean): Boolean {
        for (it in items) {
            when (it) {
                is WsMessage -> addWs(it, tls)
                is HttpExchange -> list += NetEntry(nextId++, it.connId, it, tls, ws = it.status == 101, cut = cut || it.truncated,
                    peer = peer(it.connId))
                is RawChunk -> list += NetEntry(nextId++, it.connId, it, tls, cut = cut || it.truncated, peer = peer(it.connId))
            }
        }
        return items.isNotEmpty()
    }

    private fun addWs(m: WsMessage, tls: Boolean) {
        var id = wsEntry[m.connId]
        var idx = if (id == null) -1 else list.indexOfLast { it.id == id }
        if (idx < 0) {
            // La fila del 101 (si sigue en la ventana) pasa a ser la fila de la conexión.
            idx = list.indexOfLast { it.connId == m.connId && it.item is HttpExchange && (it.item as HttpExchange).status == 101 }
            if (idx >= 0) {
                id = list[idx].id
                wsEntry[m.connId] = id
            }
        }
        if (idx < 0) {
            val nid = nextId++
            wsEntry[m.connId] = nid
            list += NetEntry(nid, m.connId, m, tls, ws = true, wsMessages = listOf(m), peer = peer(m.connId))
        } else {
            val e = list[idx]
            list[idx] = e.copy(ws = true, wsMessages = (e.wsMessages + m).takeLast(WS_MAX_MESSAGES))
        }
    }

    /** Cierra conexiones sin actividad en [idleNs] (tiempo de ganchos). */
    private fun expire(): Boolean {
        var changed = false
        val stale = conns.entries.filter { now - it.value.lastTs > idleNs }.map { it.key }
        for (id in stale) changed = closeConn(id) or changed
        return changed
    }

    private fun closeConn(connId: Long): Boolean {
        val info = conns.remove(connId)
        wsEntry.remove(connId); encEntry.remove(connId)
        if (info == null || info.encrypted) return false
        val items = try { assembler.close(connId) } catch (e: Exception) { emptyList() }
        return addItems(items, info.tls, cut = true)
    }

    /** Posición en la lista (orden de terminación): lo terminado cuenta por su fin; un stream abierto ya insertado, por su inicio. */
    private fun timeOf(e: NetEntry): Long = when (val x = e.item) {
        is HttpExchange -> if (e.id >= OPEN_ID_BASE || x.endTs <= 0) x.startTs else x.endTs
        is RawChunk -> x.ts
        else -> Long.MIN_VALUE
    }

    private fun evict() {
        var total = list.sumOf { it.size }
        while (list.size > 1 && (list.size > window || total > maxBytes)) {
            // Evicta lo más viejo, pero salta lo fijado/que casa una regla (retención). shortcut: si lo retenido
            // desborda la ventana en KEEP_HEADROOM, cae lo más viejo aunque esté retenido (cota de memoria).
            val idx = if (list.size > window + KEEP_HEADROOM || total > keepMaxBytes) 0 else list.indexOfFirst { !keep(it) }
            if (idx < 0) break
            val r = list.removeAt(idx)
            total -= r.size
            if (wsEntry[r.connId] == r.id) wsEntry.remove(r.connId)
            if (encEntry[r.connId] == r.id) encEntry.remove(r.connId)
        }
    }

    private companion object { const val KEEP_HEADROOM = 2000 }
}

/**
 * Feed de la pestaña Red, uno por sesión (vive en el BubbleController). Lee desde el principio de la sesión (el
 * reensamblado necesita el flujo completo) en páginas de [NET_PAGE] filas y el cursor avanza siempre hasta la última
 * fila examinada, coincida o no con la categoría.
 */
internal class NetFeed(
    private val src: HookSource, private val sessionId: Long, private val state: NetState = NetState(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Eventos de intervención con `seq` > el cursor (kind 3 = respuesta servida); null = sin intervención. */
    private val ivLog: ((Long) -> List<IvLogRow>)? = null,
) {
    private var ivSeq = 0L

    private fun pollIvServed() {
        val f = ivLog ?: return
        while (true) {
            val page = f(ivSeq)
            for (r in page) if (r.kind == 3 && r.objId != 0L) state.ivServed(r.objId, r.ruleId)
            if (page.isEmpty()) return
            ivSeq = page.last().seq
            if (page.size < IV_PAGE) return
        }
    }

    private val throttle = DefsThrottle(clock)
    private var lastSeq = 0L
    private var lastDataAt = 0L
    private var defs: Map<Int, AgentMessage.HookDef> = emptyMap()
        set(v) { field = v; unavailable.value = unavailableHooks(v, net = true); disabled.value = disabledHooks(v, net = true) }
    /** Ganchos de red "(no disponible)" de la sesión (sin prefijo). */
    val unavailable = MutableStateFlow<List<String>>(emptyList())
    /** Ganchos de red "(desactivado)" por una opción del agente (sin prefijo). */
    val disabled = MutableStateFlow<List<String>>(emptyList())
    val entries = MutableStateFlow<List<NetEntry>>(emptyList())
    val follow = MutableStateFlow(true)
    val showEncrypted = MutableStateFlow(false)
    /** Detalle abierto (sobrevive al cambio de pestaña). */
    val detail = MutableStateFlow<NetEntry?>(null)

    private val pending = PendingRows()

    /**
     * Sondea hasta que [finished] sea true (entonces hace un último sondeo y deja la última foto visible).
     * [pollMs]: 300 ms con el panel abierto, 1 s oculto.
     */
    suspend fun run(finished: () -> Boolean = { false }, pollMs: () -> Long = { NET_POLL_MS }) = withContext(Dispatchers.IO) {
        try {
            while (isActive) {
                val last = finished()
                try {
                    pollOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Inspector", "red: lectura de ganchos", e)
                }
                if (last) break
                delay(pollMs())
            }
        } finally {
            // Fin de sesión o cancelación: lo retenido por el reordenado no debe perderse.
            if (state.flushIdle()) entries.value = state.entries
        }
    }

    suspend fun pollOnce() {
        // Un gancho "(no disponible) X" puede pasar a "X" (otro class loader): se refresca con el mismo freno.
        if (defs.isEmpty() || ((pending.size > 0 || unavailable.value.isNotEmpty()) && throttle.due())) defs = src.defs(sessionId)
        pending.release(defs).takeIf { it.isNotEmpty() }?.let { if (state.ingest(it, defs)) entries.value = state.entries }
        while (true) {
            val fetch = defs.values.filter { it.category == HookToNetChunk.CATEGORY }.map { it.hookId }.toSet()
            val page = src.scan(sessionId, lastSeq, NET_PAGE, fetch, defs.keys)
            // Después del scan: si los bytes servidos ya son visibles, su IV_EVENT 3 anterior también (así el ruleId se resuelve).
            pollIvServed()
            if (page.scanned == 0) {
                if (state.held > 0 && clock() - lastDataAt >= NET_REORDER_IDLE_MS && state.flushIdle()) entries.value = state.entries
                return
            }
            lastDataAt = clock()
            if (page.rows.any { it.hook.hookId !in defs } && throttle.due()) defs = src.defs(sessionId)
            // Una fila cuya definición aún no llegó se retiene (acotada) y se reintenta tras el próximo refresco.
            val (known, unknown) = page.rows.partition { it.hook.hookId in defs }
            pending.hold(unknown)
            try {
                if (state.ingest(known, defs)) entries.value = state.entries
            } finally {
                lastSeq = page.maxSeq
            }
            if (page.scanned < NET_PAGE) return
            yield()
        }
    }
}
