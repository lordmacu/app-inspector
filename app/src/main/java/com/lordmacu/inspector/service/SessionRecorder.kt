package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SessionRecorder(private val storeFor: (String) -> SessionStore, private val now: () -> Long) {
    suspend fun record(
        pkg: String, version: String, pid: Int,
        messages: Flow<AgentMessage>, onState: (LiveSession) -> Unit,
    ) {
        val store = storeFor(pkg)
        val sessionId = store.openSession(version, pid, now())
        var events = 0L
        var dropped = 0L
        var capturing = false
        val buf = ArrayList<AgentMessage>(MAX_BATCH)

        fun publish() = onState(LiveSession(pkg, sessionId, events, dropped, capturing))
        fun flush() {
            if (buf.isEmpty()) return
            store.appendBatch(sessionId, buf.toList())
            buf.clear()
            publish()
        }

        try {
            publish()
            coroutineScope {
                val ch = Channel<AgentMessage>(Channel.UNLIMITED)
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
                    val r = withTimeoutOrNull(wait) { ch.receiveCatching() }
                    if (r != null) {
                        if (r.isClosed) {
                            flush()
                            r.exceptionOrNull()?.let { throw it }
                            break
                        }
                        when (val m = r.getOrThrow()) {
                            is AgentMessage.Hello -> { capturing = m.captureOn; publish() }
                            is AgentMessage.Dropped -> { dropped = m.total; publish() }
                            is AgentMessage.Enter, is AgentMessage.Exit -> { events++; buf.add(m) }
                            else -> buf.add(m)
                        }
                    }
                    if (buf.size >= MAX_BATCH || (System.nanoTime() - last) / 1_000_000 >= FLUSH_MS) {
                        flush()
                        last = System.nanoTime()
                    }
                }
            }
        } finally {
            // Siempre cerrar: fin normal, excepción o cancelación.
            withContext(NonCancellable) {
                runCatching { flush() }
                store.closeSession(sessionId, now(), dropped)
                publish()
            }
        }
    }

    private companion object {
        const val MAX_BATCH = 500
        const val FLUSH_MS = 100L
    }
}
