package com.lordmacu.inspector.service

import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** SocketLink: lector bloqueante + trySendBlocking sin búfer propio, cancelación que destraba el read. */
class SocketLinkTest {
    // Un bloqueo mutuo aquí colgaría al runBlocking del test para siempre (withTimeout no basta: espera a sus hijos).
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    /** Fuente infinita: cada read entrega un mensaje al instante; [blockAfter] lecturas después bloquea como un socket. */
    private class FakeSource(private val blockAfter: Long = Long.MAX_VALUE, private val onRead: (Long) -> Unit = {}) : AgentSource {
        val reads = AtomicLong(0)
        val closed = AtomicBoolean(false)
        private val unblock = LinkedBlockingQueue<Unit>()
        override fun send(frame: ByteArray) {}
        override fun messages(): Sequence<AgentMessage> = generateSequence {
            if (closed.get()) throw java.io.IOException("cerrado")
            if (reads.get() >= blockAfter) {
                unblock.take()  // read bloqueado: solo close() lo destraba
                throw java.io.IOException("cerrado")
            }
            AgentMessage.Dropped(reads.incrementAndGet().also(onRead))
        }
        override fun close() { closed.set(true); unblock.offer(Unit) }
    }

    @Test fun takeThenCancelClosesSocket() = runBlocking {
        val src = FakeSource()
        val got = withTimeout(5_000) { SocketLink(src).messages().take(3).toList() }
        assertEquals(listOf(1L, 2L, 3L), got.map { (it as AgentMessage.Dropped).total })
        assertTrue(src.closed.get())
    }

    @Test fun noOwnBufferReaderStaysCloseToCollector() = runBlocking {
        val collected = AtomicLong(0)
        val maxAhead = AtomicLong(0)
        // El adelanto se mide en el propio read (sin tiempos): cuántos mensajes leyó el lector que el colector no tomó.
        val src = FakeSource(onRead = { n -> maxAhead.accumulateAndGet(n - collected.get(), ::maxOf) })
        SocketLink(src).messages().take(200).collect {
            val c = collected.incrementAndGet()
            // Condición, no espera fija: el lector ya leyó el siguiente y quedó bloqueado entregándolo. Con un búfer
            // propio seguiría leyendo y el adelanto medido en onRead crecería.
            while (src.reads.get() < c + 1) Thread.onSpinWait()
        }
        // RENDEZVOUS: a lo sumo el que espera entrega más el leído antes de que el colector cuente el anterior.
        assertTrue("adelanto=${maxAhead.get()}", maxAhead.get() <= 2)
    }

    @Test fun cancelWhileReaderBlockedInTrySendBlocking() = runBlocking {
        val src = FakeSource()
        val first = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            SocketLink(src).messages().collect { first.complete(Unit); awaitCancellation() }
        }
        withTimeout(5_000) { first.await() }
        // El lector quedó bloqueado en trySendBlocking (el colector no recibe): cancelar debe terminar todo.
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(src.closed.get())
        val n = src.reads.get()
        delay(100)
        assertEquals(n, src.reads.get())  // el hilo lector ya no lee
    }

    @Test fun cancelWhileReaderBlockedInRead() = runBlocking {
        val src = FakeSource(blockAfter = 1)
        val first = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { SocketLink(src).messages().collect { first.complete(Unit) } }
        withTimeout(5_000) { first.await() }
        withTimeout(5_000) { job.cancelAndJoin() }  // awaitClose cierra el socket y destraba el read
        assertTrue(src.closed.get())
    }
}
