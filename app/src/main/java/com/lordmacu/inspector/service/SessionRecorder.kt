package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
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
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
/**
 * Persiste los mensajes de una sesión. El canal intermedio está acotado a [capacity]: si SQLite no da abasto,
 * `send` se suspende, el lector del socket deja de leer y el agente descarta (y cuenta) en su lado.
 */
class SessionRecorder(
    private val storeFor: (String) -> SessionStore,
    private val capacity: Int = CAPACITY,
    private val maxBatch: Int = MAX_BATCH,
    private val now: () -> Long,
) {
    suspend fun record(
        pkg: String, version: String, pid: Int,
        messages: Flow<AgentMessage>, onState: (LiveSession) -> Unit,
    ) {
        val store = storeFor(pkg)
        val sessionId = store.openSession(version, pid, now())
        var events = 0L
        var dropped = 0L
        var state = SessionState.RECORDING
        val buf = ArrayList<AgentMessage>(maxBatch)

        fun publish() = onState(LiveSession(pkg, sessionId, events, dropped, capturing = false, state = state))
        fun flush() {
            if (buf.isEmpty()) return
            store.appendBatch(sessionId, buf.toList())
            buf.clear()
            publish()
        }

        try {
            publish()
            coroutineScope {
                val ch = Channel<AgentMessage>(capacity)
                launch {
                    try {
                        messages.collect { ch.send(it) }
                        ch.close()
                    } catch (e: Throwable) {
                        ch.close(e)
                        if (e is CancellationException) throw e
                    }
                }
                var last = System.nanoTime()
                while (true) {
                    val wait = (FLUSH_MS - (System.nanoTime() - last) / 1_000_000).coerceAtLeast(1)
                    val r = select<ChannelResult<AgentMessage>?> {
                        ch.onReceiveCatching { it }
                        onTimeout(wait) { null }
                    }
                    if (r != null) {
                        if (r.isClosed) {
                            flush()
                            r.exceptionOrNull()?.let { throw it }
                            break
                        }
                        when (val m = r.getOrThrow()) {
                            is AgentMessage.Hello -> publish()
                            is AgentMessage.Dropped -> { dropped = m.total; publish() }
                            is AgentMessage.Enter, is AgentMessage.Exit -> { events++; buf.add(m) }
                            else -> buf.add(m)
                        }
                    }
                    if (buf.size >= maxBatch || (System.nanoTime() - last) / 1_000_000 >= FLUSH_MS) {
                        flush()
                        last = System.nanoTime()
                    }
                }
            }
        } finally {
            // Siempre cerrar: fin normal, excepción o cancelación.
            withContext(NonCancellable) {
                runCatching { flush() }
                state = SessionState.ENDED
                store.closeSession(sessionId, now(), dropped)
                publish()
            }
        }
    }

    companion object {
        const val CAPACITY = 20_000
        const val MAX_BATCH = 5_000
        const val FLUSH_MS = 250L
    }
}
