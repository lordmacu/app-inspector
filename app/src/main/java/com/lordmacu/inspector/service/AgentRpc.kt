package com.lordmacu.inspector.service

import com.lordmacu.inspector.memory.FindResult
import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

data class TextHitResult(val obj: AgentMessage.HeapObject, val refs: AgentMessage.HeapRefs)
data class TextSearchResult(val pauseNs: Long, val total: Long, val truncated: Boolean, val hits: List<TextHitResult>)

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

    /** Bits de AGENT_CAPS de esta conexión (0 = aún no llegó o agente viejo). */
    @Volatile var caps: Int = 0
        private set

    /** true si el mensaje era de este objeto (las capacidades o la respuesta a un pedido en curso). */
    fun onMessage(m: AgentMessage): Boolean {
        if (m is AgentMessage.AgentCaps) { caps = m.bits; return true }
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
        if (caps == 0) throw MemoryException(2, "Relanzá la app para usar Memoria")
        if (caps and bit == 0) {
            throw MemoryException(2, if (bit == AgentMessage.AgentCaps.HEAP_TEXT) "Esta app no permite buscar texto en la memoria" else "Esta app no permite esa consulta de memoria")
        }
    }

    private suspend fun <T> call(ms: Long, cmd: (Int) -> ByteArray, body: suspend (next: suspend () -> AgentMessage) -> T): T {
        val id = nextReqId()
        val ch = Channel<AgentMessage>(Channel.UNLIMITED)
        pending[id] = ch
        try {
            return withTimeout(ms) {
                try { withContext(io) { send(cmd(id)) } } catch (e: IOException) { throw MemoryException(2, DISCONNECTED) }
                body { ch.receive() }
            }
        } catch (e: TimeoutCancellationException) {
            throw MemoryException(4, "El agente no respondió a tiempo")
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
    suspend fun classes(classSig: String): List<AgentMessage.HeapObject> {
        need(AgentMessage.AgentCaps.HEAP)
        return objects(SHORT_MS) { Commands.heapFindClasses(it, classSig) }.objects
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

    suspend fun textSearch(pattern: ByteArray, where: Int, mode: Int, max: Int = 100): TextSearchResult {
        need(AgentMessage.AgentCaps.HEAP_TEXT)
        return call(LONG_MS, { Commands.heapFindText(it, pattern, where, mode, max) }) { next ->
            val hits = ArrayList<TextHitResult>()
            var last: AgentMessage.HeapObject? = null
            while (true) when (val m = next()) {
                is AgentMessage.HeapObject -> { if (last != null) unexpected(); last = m }
                is AgentMessage.HeapRefs -> { hits += TextHitResult(last ?: unexpected(), m); last = null }
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0 && m.status != 5) fail(m)
                    if (last != null) unexpected()
                    return@call TextSearchResult(m.pauseNs, m.count, m.status == 5, hits)
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** [handle] de clase → vista de estáticos. */
    suspend fun open(handle: Long, index: Int? = null, from: Int = 0): AgentMessage.HeapObject {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.objOpen(it, handle, index, from) }) { next ->
            var obj: AgentMessage.HeapObject? = null
            while (true) when (val m = next()) {
                is AgentMessage.HeapObject -> if (obj == null) obj = m
                is AgentMessage.ReplyStatus -> {
                    if (m.status != 0 && m.status != 5) fail(m)
                    return@call obj ?: unexpected()
                }
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    suspend fun referrers(handle: Long, max: Int = 50): AgentMessage.HeapRefs {
        need(AgentMessage.AgentCaps.HEAP)
        return call(SHORT_MS, { Commands.objReferrers(it, handle, max) }) { next ->
            while (true) when (val m = next()) {
                is AgentMessage.HeapRefs -> return@call m
                is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m) else unexpected()
                else -> unexpected()
            }
            @Suppress("UNREACHABLE_CODE") unexpected()
        }
    }

    /** Muestrea asignaciones hasta [maxMs], o hasta que [stop] emita; devuelve el resumen. */
    suspend fun alloc(sampleEvery: Int, maxMs: Int, stop: Flow<Unit> = emptyFlow()): AgentMessage.AllocStats {
        need(AgentMessage.AgentCaps.ALLOC)
        var watcher: Job? = null
        try {
            return call(maxMs + 10_000L, { Commands.allocStart(it, sampleEvery, maxMs) }) { next ->
                // Primero el REPLY_STATUS de arranque; recién ahí se escucha el "parar".
                while (true) when (val m = next()) {
                    is AgentMessage.ReplyStatus -> { if (m.status != 0) fail(m); break }
                    is AgentMessage.AllocStats -> return@call m
                    else -> unexpected()
                }
                watcher = scope.launch { stop.first(); runCatching { withContext(io) { send(Commands.allocStop(nextReqId())) } } }
                while (true) when (val m = next()) {
                    is AgentMessage.AllocStats -> {
                        if (m.status != 0 && m.status != 5) throw MemoryException(m.status, statusMessage(m.status, ""))
                        return@call m
                    }
                    is AgentMessage.ReplyStatus -> if (m.status != 0) fail(m)
                    else -> unexpected()
                }
                @Suppress("UNREACHABLE_CODE") unexpected()
            }
        } finally { watcher?.cancel() }
    }

    companion object {
        const val LONG_MS = 60_000L
        const val SHORT_MS = 10_000L
        private const val DISCONNECTED = "La app se desconectó"

        fun statusMessage(status: Int, detail: String): String = when (status) {
            1 -> "La app está ocupada con otra consulta de memoria"
            2 -> "Esta app no admite esa consulta de memoria"
            3 -> "El objeto ya no existe (lo liberó el recolector)"
            4 -> "El agente no pudo leer la memoria" + if (detail.isNotEmpty()) ": $detail" else ""
            5 -> "Resultado recortado"
            6 -> "Pedido inválido"
            else -> "Error de memoria ($status)"
        }
    }
}
