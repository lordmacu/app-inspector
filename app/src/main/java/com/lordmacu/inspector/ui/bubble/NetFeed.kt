package com.lordmacu.inspector.ui.bubble

import android.util.Log
import com.lordmacu.inspector.net.ConnectionAssembler
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.net.WsMessage
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal const val NET_WINDOW = 500
private const val NET_PAGE = 500
private const val NET_POLL_MS = 300L

/** Ítem de la lista Red con el orden de llegada. */
internal class NetEntry(val id: Long, val item: NetItem, val tls: Boolean)

/**
 * Lógica pura de la pestaña Red: recibe filas de ganchos en orden, las pasa por un [ConnectionAssembler] propio y
 * conserva solo los últimos [NET_WINDOW] ítems.
 */
internal class NetState(private val window: Int = NET_WINDOW) {
    private val assembler = ConnectionAssembler()
    private val tlsConns = HashSet<Long>()
    private val wsConns = HashSet<Long>()
    private var nextId = 1L
    var entries: List<NetEntry> = emptyList()
        private set

    fun isWs(connId: Long) = connId in wsConns

    /** Mensajes WebSocket de [connId] dentro de la ventana, en orden. */
    fun wsMessages(connId: Long): List<WsMessage> =
        entries.mapNotNull { it.item as? WsMessage }.filter { it.connId == connId }

    /** Procesa [rows]; devuelve true si cambió la lista. */
    fun ingest(rows: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>): Boolean {
        val produced = ArrayList<NetItem>()
        for (r in rows) {
            val m = HookToNetChunk.map(r.hook, defs[r.hook.hookId]) ?: continue
            if (m.chunk.tls) tlsConns += m.chunk.connId
            produced += assembler.feed(m.chunk)
        }
        if (produced.isEmpty()) return false
        for (it in produced) if (it is WsMessage) wsConns += it.connId
        val added = produced.map { NetEntry(nextId++, it, it.connId in tlsConns) }
        entries = (entries + added).takeLast(window)
        return true
    }

    fun isWsUpgrade(item: NetItem) = item is HttpExchange && item.status == 101
}

/** Encuesta `hooks` de la sesión en IO (cada 300 ms) y publica la ventana de ítems de red. */
internal class NetFeed(private val store: SessionStore, private val sessionId: Long) {
    private val state = NetState()
    private var lastSeq = 0L
    private var defs: Map<Int, AgentMessage.HookDef> = emptyMap()
    val entries = MutableStateFlow<List<NetEntry>>(emptyList())

    fun isWs(connId: Long) = state.isWs(connId)
    fun wsMessages(connId: Long) = state.wsMessages(connId)

    suspend fun run() = withContext(Dispatchers.IO) {
        while (isActive) {
            try {
                pollOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Inspector", "red: lectura de ganchos", e)
            }
            delay(NET_POLL_MS)
        }
    }

    private fun pollOnce() {
        while (true) {
            // Siempre se lee desde seq 0 sin perder nada: el reensamblado necesita el flujo completo.
            val page = store.hooks(sessionId, lastSeq, NET_PAGE, HookToNetChunk.CATEGORY)
            if (page.isEmpty()) return
            if (page.any { it.hook.hookId !in defs }) defs = store.hookDefs(sessionId)
            if (state.ingest(page, defs)) entries.value = state.entries
            lastSeq = page.last().seq
            if (page.size < NET_PAGE) return
        }
    }
}
