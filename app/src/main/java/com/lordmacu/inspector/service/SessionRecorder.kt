package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.CaptureStore
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.WireValue
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.MessageSize
import com.lordmacu.inspector.wire.NativeLib
import com.lordmacu.inspector.wire.NativeLibsJson
import com.lordmacu.inspector.wire.ProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/** El agente habla un protocolo más nuevo que el que entiende este Inspector. */
class UnsupportedProtocolException(val version: Int) : ProtocolException("protocolo v$version no soportado")

@OptIn(ExperimentalCoroutinesApi::class)
/**
 * Persiste los mensajes de una sesión. Único búfer del Inspector: un canal acotado a [capacity] mensajes y, además,
 * a [budgetBytes] (estimados con [MessageSize]) entre el canal y el lote en curso. Si SQLite no da abasto, el
 * productor se suspende, el lector del socket deja de leer y el agente descarta (y cuenta) en su lado.
 * Los lotes se cortan por cantidad ([maxBatch]), por bytes ([maxBatchBytes]) o por tiempo ([FLUSH_MS]).
 */
class SessionRecorder(
    private val storeFor: (String) -> SessionStore,
    private val capacity: Int = CAPACITY,
    private val maxBatch: Int = MAX_BATCH,
    private val maxBatchBytes: Long = MAX_BATCH_BYTES,
    private val budgetBytes: Long = BUDGET_BYTES,
    /** Tras cerrar la sesión (p. ej. exportarla); no debe bloquear: quien lo da encola. */
    private val onClosed: (String, Long) -> Unit = { _, _ -> },
    private val now: () -> Long,
) {
    suspend fun record(
        pkg: String, version: String, pid: Int,
        messages: Flow<AgentMessage>,
        /** Recibe Hello y Reply (no se guardan). No debe bloquear al grabador: quien manda comandos usa su propio scope. */
        onControl: (AgentMessage) -> Unit = {},
        /** Nombres reales para indexar y resumir las capturas: ya resuelto (parsear un mapping dentro de la transacción de escritura frenaría al grabador). */
        names: NameResolver = NameResolver.Raw,
        onState: (LiveSession) -> Unit,
    ) {
        val store = storeFor(pkg)
        val sessionId = store.openSession(version, pid, now())
        var events = 0L
        var dropped = 0L
        var unknown = 0L
        var hooks = 0L
        var hookDropped = 0L
        var predicateEvents = 0L
        val hookDefs = HashMap<Int, AgentMessage.HookDef>()
        val caps = HashMap<String, CaptureLive>()  // por nombre de gancho; el estado (HOOKS_RESULT) lo pone el controlador
        store.captureNames[sessionId] = names
        var nativeLibs = emptyList<NativeLib>()
        var state = SessionState.RECORDING
        val buf = ArrayList<AgentMessage>(minOf(maxBatch, 1024))
        // Presupuesto en KiB (Semaphore de permisos): se toma antes de encolar y se devuelve al persistir.
        val budgetKiB = (budgetBytes / 1024).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        val budget = Semaphore(budgetKiB)
        fun units(m: AgentMessage): Int = ((MessageSize.of(m) + 1023) / 1024).coerceIn(1, budgetKiB.toLong()).toInt()
        fun release(n: Int) = repeat(n) { budget.release() }
        var bufUnits = 0
        var bufBytes = 0L

        fun publish() = onState(
            LiveSession(pkg, sessionId, events, dropped, capturing = false, state = state, pid = pid, unknown = unknown, hooks = hooks, hookDropped = hookDropped, predicateEvents = predicateEvents, nativeLibs = nativeLibs, captures = caps.toMap()),
        )
        fun flush() {
            if (buf.isEmpty()) return
            // Las capturas (copias de hasta decenas de KiB) van en transacciones aparte de ~CAPTURE_CHUNK_BYTES: una ráfaga de 1 MiB en una sola
            // transacción tendría al grabador (y el bloqueo de escritura) ocupado cientos de ms. Primero lo demás (eventos, definiciones, contadores).
            val (caps, rest) = buf.partition { it is AgentMessage.Hook && hookDefs[it.hookId]?.category == CaptureStore.CATEGORY && it.values.any { v -> v is WireValue.Bytes } }
            try {
                if (rest.isNotEmpty() || caps.isEmpty()) store.appendBatch(sessionId, rest)
                var chunk = ArrayList<AgentMessage>(); var chunkBytes = 0L
                for (m in caps) {
                    val sz = MessageSize.of(m)
                    if (chunk.isNotEmpty() && chunkBytes + sz > CAPTURE_CHUNK_BYTES) { store.appendBatch(sessionId, chunk); chunk = ArrayList(); chunkBytes = 0 }
                    chunk.add(m); chunkBytes += sz
                }
                if (chunk.isNotEmpty()) store.appendBatch(sessionId, chunk)
            } finally {
                // Aunque falle un lote: sin vaciar, el flush final del finally reinsertaría lo ya guardado (duplicados) y no devolvería el presupuesto.
                buf.clear()
                release(bufUnits)
                bufUnits = 0
                bufBytes = 0
            }
            publish()
        }

        try {
            publish()
            coroutineScope {
                val ch = Channel<AgentMessage>(capacity)
                launch {
                    try {
                        messages.collect { m ->
                            repeat(units(m)) { budget.acquire() }
                            ch.send(m)
                        }
                        ch.close()
                    } catch (e: Throwable) {
                        ch.close(e)
                        if (e is CancellationException) throw e
                    }
                }
                var last = System.nanoTime()
                while (true) {
                    val wait = (FLUSH_MS - (System.nanoTime() - last) / 1_000_000).coerceAtLeast(1)
                    // con cola pendiente no se arma un select por mensaje
                    val r = ch.tryReceive().takeUnless { it.isFailure && !it.isClosed } ?: select<ChannelResult<AgentMessage>?> {
                        ch.onReceiveCatching { it }
                        onTimeout(wait) { null }
                    }
                    if (r != null) {
                        if (r.isClosed) {
                            flush()
                            r.exceptionOrNull()?.let { throw it }
                            break
                        }
                        val m = r.getOrThrow()
                        val u = units(m)
                        when (m) {
                            is AgentMessage.Hello -> {
                                release(u)
                                if (m.version > AgentMessage.PROTOCOL_VERSION) throw UnsupportedProtocolException(m.version)
                                runCatching { onControl(m) }
                                publish()
                            }
                            is AgentMessage.Reply, is AgentMessage.AgentCaps -> { release(u); runCatching { onControl(m) } }
                            is AgentMessage.IvParked, is AgentMessage.IvResumed, is AgentMessage.IvEvent -> { release(u); runCatching { onControl(m) } }
                            is AgentMessage.Dropped -> { release(u); dropped = m.total; hookDropped = m.hooks; publish() }
                            is AgentMessage.NativeLibs -> {  // el último conjunto reemplaza (puede repetirse); no pasa por appendBatch
                                release(u)
                                if (m.libs != nativeLibs) { nativeLibs = m.libs; store.setNativeLibs(sessionId, NativeLibsJson.encode(m.libs)) }
                                publish()
                            }
                            is AgentMessage.Unknown -> { release(u); unknown++ }  // mensaje de un agente más nuevo
                            else -> {
                                if (m is AgentMessage.Enter || m is AgentMessage.Exit) events++
                                else if (m is AgentMessage.HookDef) hookDefs[m.hookId] = m
                                else if (m is AgentMessage.Hook) {
                                    val def = hookDefs[m.hookId]
                                    if (def?.category == CaptureStore.CATEGORY) {
                                        // Una captura (con copias) o el resumen por segundo (solo contadores): en ambos casos suben los contadores en vivo.
                                        if (def.name.startsWith(com.lordmacu.inspector.capture.CaptureConfig.PREDICATE_PREFIX)) predicateEvents++
                                        val cur = caps[def.name] ?: CaptureLive()
                                        val stored = if (m.values.any { it is WireValue.Bytes }) 1 else 0
                                        caps[def.name] = cur.copy(
                                            omitted = (m.values.getOrNull(0) as? WireValue.IntV)?.v?.toLong() ?: cur.omitted,
                                            trimmed = (m.values.getOrNull(1) as? WireValue.IntV)?.v?.toLong() ?: cur.trimmed,
                                            stored = cur.stored + stored,
                                        )
                                    } else hooks++
                                }
                                buf.add(m)
                                bufUnits += u
                                bufBytes += MessageSize.of(m)
                            }
                        }
                    }
                    if (buf.size >= maxBatch || bufBytes >= maxBatchBytes || (System.nanoTime() - last) / 1_000_000 >= FLUSH_MS) {
                        flush()
                        last = System.nanoTime()
                    }
                }
            }
        } finally {
            // Siempre cerrar: fin normal, excepción o cancelación.
            withContext(NonCancellable) {
                runCatching { flush() }
                store.captureNames.remove(sessionId)
                state = SessionState.ENDED
                store.closeSession(sessionId, now(), dropped)
                runCatching { onClosed(pkg, sessionId) }
                publish()
                // Poda de sesiones viejas de esta app, en IO y tras publicar: no retrasa el cierre.
                runCatching { withContext(kotlinx.coroutines.Dispatchers.IO) { store.pruneOldSessions() } }
            }
        }
    }

    companion object {
        const val CAPACITY = 2_000
        const val MAX_BATCH = 2_000
        const val MAX_BATCH_BYTES = 4L shl 20
        const val BUDGET_BYTES = 16L shl 20
        const val FLUSH_MS = 250L
        const val CAPTURE_CHUNK_BYTES = 96L shl 10
    }
}
