package com.lordmacu.inspector.service

import com.lordmacu.inspector.memory.FindResult
import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.NativeHook
import com.lordmacu.inspector.wire.NativeModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

data class TextHitResult(val obj: AgentMessage.HeapObject, val refs: AgentMessage.HeapRefs)
/** Resultado de un `native-hook set`: [id] = ranura 0..7, [address] = `0x...`, [desc] = `módulo+0xoff`. */
data class NativeHookSetResult(val id: Int, val address: String, val desc: String)

/** Respuesta a STATE_WATCH: [pending] = la clase aún no está cargada, la vigilancia se armará al cargarla. */
data class StateWatchReply(val watchId: Int, val pending: Boolean, val message: String)
/** Resultado con lo que hay que avisar: [truncated] = status 5 (se cortó; [value] es lo recibido). */
data class RpcResult<T>(val value: T, val truncated: Boolean = false, val pauseNs: Long = 0, val total: Long? = null)
data class TextSearchResult(val pauseNs: Long, val total: Long, val truncated: Boolean, val hits: List<TextHitResult>, val scannedTo: Long = 0)

/**
 * Pedidos de memoria al agente: correlaciona por `reqId` los `Reply` de UNA conexión (una instancia por conexión:
 * [onDisconnected] la deja cerrada). El agente puede cortar los datos por contrapresión, pero el `REPLY_STATUS` final
 * siempre llega salvo que cambie la conexión; igual todo pedido tiene su plazo.
 * [send] se ejecuta en [io] (nunca en el hilo principal); [nextReqId] debe dar valores distintos de 0 y únicos
 * (el controlador comparte su contador con HOOKS_ADD).
 */
class AgentRpc(
    private val send: (ByteArray) -> Unit,
    private val scope: CoroutineScope,
    private val nextReqId: () -> Int = AtomicInteger(0).let { c -> { c.incrementAndGet().let { if (it == 0) c.incrementAndGet() else it } } },
    private val io: CoroutineContext = Dispatchers.IO,
) {
    private val pending = ConcurrentHashMap<Int, Channel<AgentMessage>>()
    @Volatile private var closed = false

    /** Bits de AGENT_CAPS de esta conexión (0 = aún no llegó, agente viejo o sin memoria). */
    @Volatile var caps: Int = 0
        private set
    @Volatile private var capsSeen = false
    @Volatile var helloVersion = 0; private set

    /** true si el mensaje era de este objeto (las capacidades o la respuesta a un pedido en curso). */
    fun onMessage(m: AgentMessage): Boolean {
        if (m is AgentMessage.AgentCaps) { caps = m.bits; capsSeen = true; return true }
        if (m is AgentMessage.Hello) { helloVersion = m.version; return false }  // sigue su camino: solo se anota la versión
        if (m !is AgentMessage.Reply) return false
        val ch = pending[m.reqId] ?: return false
        return ch.trySend(m).isSuccess
    }

    /** Falla lo pendiente (y todo pedido posterior): la conexión murió, sus respuestas no vendrán. */
    fun onDisconnected() {
        closed = true
        val e = MemoryException(2, DISCONNECTED)
        for (ch in pending.values) ch.close(e)
    }

    private fun need(bit: Int) {
        if (closed) throw MemoryException(2, DISCONNECTED)
        if (!capsSeen) {
            throw MemoryException(2, if (helloVersion in 1..2) "Relanza la app para usar Memoria" else "El agente aún no anunció sus capacidades; reintenta en un momento")
        }
        if (caps == 0) throw MemoryException(2, "La Memoria todavía no está lista en esta app; reintenta en un momento")
        if (caps and bit == 0) {
            throw MemoryException(2, if (bit == AgentMessage.AgentCaps.HEAP_TEXT) "Esta app no permite buscar texto en la memoria" else "Esta app no permite esa consulta de memoria")
        }
    }

    private suspend fun doSend(frame: ByteArray) {
        try { withContext(io) { send(frame) } } catch (e: CancellationException) { throw e } catch (e: Exception) { throw MemoryException(2, DISCONNECTED) }
    }

    /** Traza en vivo (fire-and-forget; sin caps: start/stop/filters los entiende cualquier agente). */
    suspend fun traceStart() = doSend(Commands.start())
    suspend fun traceStop() = doSend(Commands.stop())
    suspend fun traceFilters(include: List<String>, exclude: List<String>) = doSend(Commands.filters(include, exclude))

    private suspend fun <T> call(ms: Long, cmd: (Int) -> ByteArray, body: suspend (next: suspend () -> AgentMessage) -> T): T {
        val id = nextReqId()
        val frame = try { cmd(id) } catch (e: IllegalArgumentException) { throw MemoryException(6, "Pedido inválido: ${e.message}") }
        val ch = Channel<AgentMessage>(Channel.UNLIMITED)
        pending[id] = ch
        try {
            if (closed) throw MemoryException(2, DISCONNECTED)  // onDisconnected pudo correr entre need() y aquí
            return withTimeout(ms) {
                doSend(frame)
                body { ch.receive() }
            }
        } catch (e: TimeoutCancellationException) {
            throw MemoryException(4, TIMEOUT)
        } finally {
            pending.remove(id)
            ch.close()
        }
    }

    private fun fail(s: AgentMessage.ReplyStatus): Nothing = throw MemoryException(s.status, statusMessage(s.status, s.message))
    private fun unexpected(): Nothing = throw MemoryException(4, "Respuesta inesperada del agente")

    suspend fun heapHisto(top: Int = 300): AgentMessage.HeapHistoResult {
        need(AgentMessage.AgentCaps.HEAP)
        return call(LONG_MS, { Commands.heapHisto(it, top) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.HeapHistoResult -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    suspend fun heapFind(classSig: String, max: Int = 200, sub: Boolean = false, hash: Int? = null): FindResult<AgentMessage.HeapObject> {
        need(AgentMessage.AgentCaps.HEAP)
        return objects(LONG_MS) { Commands.heapFind(it, classSig, max, sub, hash) }
    }

    /** Vistas de estáticos de las clases cargadas con esa firma. */
    suspend fun classes(classSig: String): RpcResult<List<AgentMessage.HeapObject>> {
        need(AgentMessage.AgentCaps.HEAP)
        return objects(SHORT_MS) { Commands.heapFindClasses(it, classSig) }.let { RpcResult(it.objects, it.truncated, it.pauseNs, it.total) }
    }

    private suspend fun objects(ms: Long, cmd: (Int) -> ByteArray): FindResult<AgentMessage.HeapObject> =
        call(ms, cmd) { next ->
            val objs = ArrayList<AgentMessage.HeapObject>()
            while (true) when (val m = next()) {
                is AgentMessage.HeapObject -> objs += m
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0 && m.status != 5) fail(m)
                    return@call FindResult(objs, m.count, m.status == 5, m.pauseNs)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }

    suspend fun textSearch(pattern: ByteArray, where: Int, mode: Int, max: Int = 100, after: Int = 0): TextSearchResult {
        need(AgentMessage.AgentCaps.HEAP_TEXT)
        return call(LONG_MS, { Commands.heapFindText(it, pattern, where, mode, max, after) }) { next ->
            val hits = ArrayList<TextHitResult>()
            var last: AgentMessage.HeapObject? = null
            while (true) when (val m = next()) {
                is AgentMessage.HeapObject -> { if (last != null) unexpected(); last = m }
                is AgentMessage.HeapRefs -> {
                    if (m.status != 0 && m.status != 5) throw MemoryException(m.status, statusMessage(m.status, ""))
                    // status 5 de un HEAP_REFS = retenedores incompletos de ESA coincidencia (no recorta la búsqueda)
                    hits += TextHitResult(last ?: unexpected(), m); last = null
                }
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0 && m.status != 5) fail(m)
                    // Contrapresión: entró el objeto y no su HEAP_REFS; con status 5 se descarta, con 0 es un error.
                    if (last != null && m.status == 0) unexpected()
                    return@call TextSearchResult(m.pauseNs, m.count, m.status == 5, hits, m.cursor)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** [handle] de clase → vista de estáticos. */
    suspend fun open(handle: Long, index: Int? = null, from: Int = 0): RpcResult<AgentMessage.HeapObject> {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.objOpen(it, handle, index, from) }) { next ->
            var obj: AgentMessage.HeapObject? = null
            while (true) when (val m = next()) {
                is AgentMessage.HeapObject -> if (obj == null) obj = m
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0 && m.status != 5) fail(m)
                    val o = obj ?: if (m.status == 5) fail(m) else unexpected()
                    return@call RpcResult(o, m.status == 5, m.pauseNs)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** PIN: [mode] 1 fija, 2 suelta, 3 suelta todos. Devuelve cuántos objetos quedaron afectados (0 al soltar uno que no estaba fijado). */
    suspend fun pin(mode: Int, handle: Long): Int {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.pin(it, mode, handle) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> { if (m.status != 0) fail(m); return@call m.count.toInt() }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /**
     * `OBJ_REFERRERS` termina siempre en `REPLY_STATUS` (con la pausa de FollowReferences), después del `HEAP_REFS`.
     * Handle vencido → `REPLY_STATUS` 3 sin `HEAP_REFS`; handle de clase → 6. Un `HEAP_REFS` que no entró en la cola
     * llega como solo el `REPLY_STATUS` 5: lista vacía y truncada. Se tolera un `HEAP_REFS` con status de error.
     */
    suspend fun referrers(handle: Long, max: Int = 50): RpcResult<AgentMessage.HeapRefs> {
        need(AgentMessage.AgentCaps.HEAP)
        var refs: AgentMessage.HeapRefs? = null
        // Un agente sin el REPLY_STATUS final (builds intermedios de la fase 5): al vencer el plazo se devuelve el
        // HEAP_REFS ya recibido, sin pausa, en vez de perderlo.
        return try { call(SHORT_MS, { Commands.objReferrers(it, handle, max) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.HeapRefs -> {
                    if (m.status != 0 && m.status != 5) throw MemoryException(m.status, statusMessage(m.status, ""))
                    if (refs == null) refs = m
                }
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0 && m.status != 5) fail(m)
                    val r = refs ?: if (m.status == 5) AgentMessage.HeapRefs(m.reqId, 5, emptyList()) else unexpected()
                    return@call RpcResult(r, r.status == 5 || m.status == 5, m.pauseNs)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        } } catch (e: MemoryException) {
            val got = refs
            if (e.status == 4 && e.message == TIMEOUT && got != null) RpcResult(got, got.status == 5, 0) else throw e
        }
    }

    /**
     * Muestrea asignaciones hasta [maxMs], o hasta que [stop] emita (debe ser `StateFlow` o tener replay: un "parar"
     * anterior al arranque se perdería); devuelve el resumen. Si se cancela o vence sin resumen, manda ALLOC_STOP.
     */
    suspend fun alloc(sampleEvery: Int, maxMs: Int, stop: Flow<Unit> = emptyFlow()): AgentMessage.AllocStats {
        need(AgentMessage.AgentCaps.ALLOC)
        var watcher: Job? = null
        var done = false
        var started = false
        try {
            return call(maxMs + 10_000L, { Commands.allocStart(it, sampleEvery, maxMs) }) { next ->
                // Primero el REPLY_STATUS de arranque; recién ahí se escucha el "parar".
                while (true) when (val m = next()) {
                    is AgentMessage.ReplyStatus -> { if (m.status != 0) fail(m); started = true; break }
                    is AgentMessage.AllocStats -> { done = true; return@call m }
                    else -> unexpected()
                }
                watcher = scope.launch { stop.firstOrNull() ?: return@launch; stopAlloc() }
                while (true) when (val m = next()) {
                    is AgentMessage.AllocStats -> {
                        done = true
                        if (m.status != 0 && m.status != 5) throw MemoryException(m.status, statusMessage(m.status, ""))
                        return@call m
                    }
                    is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m)
                    else -> unexpected()
                }
                @Suppress("UNREACHABLE_CODE") unexpected()
            }
        } finally {
            watcher?.cancel()
            if (started && !done) scope.launch { stopAlloc() }  // cancelado o vencido: que el agente apague VMObjectAlloc ya
        }
    }

    /**
     * CALL: espera el `CALL_RESULT`; el plazo del pedido es el del agente ([timeoutMs], 0 = 30 s) más [CALL_MARGIN_MS] para que
     * el agente alcance a responder su propio `status` 12. Los estados de la llamada (9, 11, 12…) vienen DENTRO del resultado;
     * un `REPLY_STATUS` de error (agente ocupado o sin soporte) sale como [MemoryException].
     */
    suspend fun call(
        classSig: String, method: String, sig: String, static: Boolean, handle: Long, onMain: Boolean, timeoutMs: Int,
        args: List<InputValue>, newInst: Boolean = false, pin: Boolean = false, observe: Boolean = false, construct: Boolean = false,
    ): AgentMessage.CallResult {
        need(AgentMessage.AgentCaps.CALL)
        val agentMs = if (timeoutMs <= 0) DEFAULT_CALL_MS else timeoutMs.toLong().coerceAtMost(Commands.MAX_CALL_TIMEOUT_MS.toLong())
        return call(agentMs + CALL_MARGIN_MS, { Commands.call(it, onMain, static, classSig, method, sig, handle, timeoutMs, args, newInst, pin, observe, construct) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.CallResult -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** Comando de intervención (0x8C-0x95): `cmd` recibe el reqId y arma la trama; devuelve el `REPLY_STATUS` (el llamador mira `status`). 10 s. */
    suspend fun ivCommand(cmd: (Int) -> ByteArray): AgentMessage.ReplyStatus =
        call(SHORT_MS, cmd) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> return@call m
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }

    /** IV_INSPECT: locales de un marco de un hilo detenido (10 s). Un estado distinto de 0 lanza [MemoryException]. */
    suspend fun ivInspect(parkId: Int, depth: Int): AgentMessage.IvFrame =
        call(SHORT_MS, { Commands.ivInspect(it, parkId, depth) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.IvFrame -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }

    /** CLASS_METHODS: no pide `allow call`, solo el hilo de memoria. */
    suspend fun methods(classSig: String, inherited: Boolean): AgentMessage.Methods {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.classMethods(it, classSig, inherited) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.Methods -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** MODULES: no usa el heap de Java, pero llega por el hilo de memoria (mismo requisito de capacidades). */
    suspend fun modules(): List<NativeModule> {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.modules(it) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.Modules -> return@call m.modules
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** NATIVE_READ de solo lectura; el agente valida que todo el rango caiga en una región legible (si no, MemoryException status 6). */
    suspend fun nativeRead(addr: Long, len: Int): ByteArray {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.nativeRead(it, addr, len) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.NativeBytes -> return@call m.data
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** HANDLE_READ: trozo [offset, offset+len) de un String/byte[]/char[]/arreglo primitivo; un error llega como REPLY_STATUS. */
    suspend fun readHandle(handle: Long, offset: Long, len: Int): AgentMessage.HandleBytes {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.handleRead(it, handle, offset, len) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.HandleBytes -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** NATIVE_FIND: el escaneo puede tardar (tope de 15 s en el agente), de ahí [LONG_MS]. */
    suspend fun nativeFind(pattern: ByteArray, module: String?, max: Int, from: Long = 0, to: Long = 0, after: Long = 0): AgentMessage.NativeHits {
        need(AgentMessage.AgentCaps.HEAP)
        // un agente anterior cierra la conexión ante bytes de sobra: sin la capacidad no se manda la cola
        if ((from != 0L || to != 0L || after != 0L) && caps and AgentMessage.AgentCaps.NATIVE_FIND_RANGE == 0)
            throw MemoryException(2, "Esta app corre un agente anterior que no admite from/to/after: reinicia la app con el Inspector actual")
        return call(LONG_MS, { Commands.nativeFind(it, pattern, module, max, from, to, after) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.NativeHits -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** DEX_SCAN: escaneo de memoria (tope de 15 s en el agente), de ahí [LONG_MS]. */
    suspend fun dexScan(max: Int, all: Boolean, from: Long, to: Long): AgentMessage.DexHits {
        need(AgentMessage.AgentCaps.HEAP)
        if (caps and AgentMessage.AgentCaps.DEX_SCAN == 0) throw MemoryException(2, "El agente de esta app es anterior: reinicia la app con el Inspector actual para usar dex-dump")
        return call(LONG_MS, { Commands.dexScan(it, max, all, from, to) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.DexHits -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** CLASS_DUMP: retransforma la clase y devuelve (handle del byte[] fijado, total de bytes); se lee con [readHandle]. */
    suspend fun classDump(classSig: String, listing: Boolean = false): Pair<Long, Long> {
        need(AgentMessage.AgentCaps.HEAP)
        if (!listing && caps and AgentMessage.AgentCaps.CLASS_DUMP == 0) throw MemoryException(2, "El agente de esta app es anterior o JVMTI no concede retransformar clases: reinicia la app con el Inspector actual para usar class-dump")
        return call(LONG_MS, { Commands.classDump(it, classSig, listing) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") })
                    return@call (m.message.toLongOrNull() ?: unexpected()) to m.count
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** CLASSES: enumera clases por interfaz ([mode] 0) o retorno JNI ([mode] 1); el recorrido puede tardar, de ahí [LONG_MS]. */
    suspend fun classes(mode: Int, query: String, inApp: Boolean, from: Int, limit: Int): AgentMessage.ClassList {
        need(AgentMessage.AgentCaps.HEAP)
        // Un agente anterior rechaza el modo 2 sin responder (60 s de espera): se corta antes con un mensaje claro.
        if (mode == 2 && caps and AgentMessage.AgentCaps.CLASSES_ASSIGNABLE == 0) throw MemoryException(2, "El agente de esta app es anterior: reinicia la app con el Inspector actual para usar --assignable-to")
        if (mode == 3 && caps and AgentMessage.AgentCaps.CLASSES_DECLARES == 0) throw MemoryException(2, "El agente de esta app es anterior: reinicia la app con el Inspector actual para usar --declares")
        if (mode == 4 && caps and AgentMessage.AgentCaps.CLASSES_ANNOTATIONS == 0) throw MemoryException(2, "El agente de esta app es anterior: reinicia la app con el Inspector actual para usar --annotated")
        if (mode == 5 && caps and AgentMessage.AgentCaps.CLASSES_ALL == 0) throw MemoryException(2, "El agente de esta app es anterior: reinicia la app con el Inspector actual para usar --all")
        return call(LONG_MS, { Commands.classes(it, mode, query, inApp, from, limit) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ClassList -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** NATIVE_HOOK_SET: engancha y devuelve la ranura + dirección. El permiso (allow intervene) lo enfuerza el agente (status 9). */
    suspend fun nativeHookSet(module: String, loc: String, maxHits: Int, dump: String, hw: Boolean = false, all: Boolean = false): NativeHookSetResult {
        need(AgentMessage.AgentCaps.HEAP)
        // insn:FAMILIA (localizar por patrón de instrucciones) solo lo entiende un agente con CAP_NHOOK_INSN.
        if (loc.startsWith("insn:") && caps and AgentMessage.AgentCaps.NHOOK_INSN == 0)
            throw MemoryException(2, "El agente de esta app es anterior: reinicia la app con el Inspector actual para usar insn:")
        return call(SHORT_MS, { Commands.nativeHookSet(it, module, loc, maxHits, dump, hw, all) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") })
                    // message = "0xADDR módulo+0xoff"
                    val addr = m.message.substringBefore(' ')
                    return@call NativeHookSetResult(m.count.toInt(), addr, m.message.substringAfter(' ', ""))
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** NATIVE_HOOK_CLEAR: quita el gancho [id] (0..7) o todos ([id] = 0xFFFF). Devuelve cuántos se quitaron. */
    suspend fun nativeHookClear(id: Int): Int {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.nativeHookClear(it, id) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> { if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") }); return@call m.count.toInt() }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** NATIVE_HOOK_LIST: ganchos nativos instalados. */
    suspend fun nativeHookList(): List<NativeHook> {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.nativeHookList(it) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.NativeHookList -> return@call m.hooks
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** STATE_WATCH: arma una vigilancia de campo; devuelve su id (count del REPLY_STATUS). */
    suspend fun stateWatch(classSig: String, field: String, sig: String, initial: Boolean, full: Boolean = false): StateWatchReply {
        needState(fields = true)
        return call(SHORT_MS, { Commands.stateWatch(it, classSig, field, sig, initial, full) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") })
                    return@call StateWatchReply(m.count.toInt(), m.message.startsWith("pendiente"), m.message)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** STATE_WATCH nativo: hw (watchpoint) o sondeo de región; el agente que no lo conoce contesta 2. */
    suspend fun stateWatchNative(module: String, value: Long, len: Int, hw: Boolean, periodMs: Int): StateWatchReply {
        needState(fields = false)
        return call(SHORT_MS, { Commands.stateWatchNative(it, module, value, len, hw, periodMs) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") })
                    return@call StateWatchReply(m.count.toInt(), false, m.message)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** STATE_UNWATCH: quita la vigilancia [watchId]. */
    suspend fun stateUnwatch(watchId: Int) {
        needState(fields = false)
        call(SHORT_MS, { Commands.stateUnwatch(it, watchId) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") })
                    return@call
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** HOOKS_ADD: arma líneas de gancho dinámicas y devuelve el estado por línea (AddState). Necesita el motor dinámico (STATE_FW). */
    suspend fun hooksAdd(lines: List<String>): List<com.lordmacu.inspector.wire.HookAddResult> {
        if (closed) throw MemoryException(2, DISCONNECTED)
        return call(SHORT_MS, { Commands.hooksAdd(it, lines) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.HooksResult -> return@call m.results
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** STATE_FRAMEWORKS: enciende/apaga los contenedores estándar en el agente (ya mismo, sin relanzar). */
    suspend fun stateFrameworks(on: Boolean) {
        if (closed) throw MemoryException(2, DISCONNECTED)
        if (caps and AgentMessage.AgentCaps.STATE_FW == 0) throw MemoryException(2,
            // Con el bit 512 el agente es nuevo: si no anuncia 1024, el motor dinámico o can_access_local_variables no están (ROM); relanzar no lo arregla.
            if (caps and AgentMessage.AgentCaps.STATE_CMDS != 0) NO_FW_ENGINE else NEEDS_RELAUNCH_FW)
        call(SHORT_MS, { Commands.stateFrameworks(it, on) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0) throw MemoryException(m.status, m.message.ifEmpty { statusMessage(m.status, "") })
                    return@call
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    private fun needState(fields: Boolean) {
        if (closed) throw MemoryException(2, DISCONNECTED)
        if (caps and AgentMessage.AgentCaps.STATE_CMDS == 0) throw MemoryException(2, "Relanza la app para vigilar estado (agente anterior)")
        if (fields && caps and AgentMessage.AgentCaps.STATE == 0) throw MemoryException(2, NO_FIELD_CAP)
    }

    private suspend fun stopAlloc() { runCatching { withContext(io) { send(Commands.allocStop(nextReqId())) } } }

    companion object {
        const val LONG_MS = 60_000L
        const val SHORT_MS = 10_000L
        const val CALL_MARGIN_MS = 5_000L
        const val DEFAULT_CALL_MS = 30_000L
        private const val TIMEOUT = "El agente no respondió a tiempo"
        private const val DISCONNECTED = "La app se desconectó"
        const val NEEDS_RELAUNCH_FW = "Relanza la app para vigilar contenedores"
        const val NO_FW_ENGINE = "Este dispositivo no permite vigilar contenedores (el ROM no da el motor de ganchos dinámicos o can_access_local_variables)"
        const val NO_FIELD_CAP = "Este dispositivo no permite vigilar campos (el ROM no da can_generate_field_modification_events)"

        fun statusMessage(status: Int, detail: String): String = when (status) {
            1 -> "La app está ocupada con otra consulta de memoria; reintenta en un momento"
            2 -> "Esta app no admite esa consulta de memoria"
            3 -> "El objeto ya no existe (GC): fíjalo con pin o con call --pin (también se pierde si la app se reconectó)"
            4 -> "El agente no pudo leer la memoria" + if (detail.isNotEmpty()) ": $detail" else ""
            5 -> detail.ifEmpty { "Resultado recortado" }
            6 -> detail.ifEmpty { "Pedido inválido" }
            else -> "Error de memoria ($status)"
        }
    }
}
