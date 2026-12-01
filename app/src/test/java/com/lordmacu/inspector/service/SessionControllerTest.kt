package com.lordmacu.inspector.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionControllerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val stores = HashMap<String, SessionStore>()
    private val recorder = SessionRecorder(
        { p -> synchronized(stores) { stores.getOrPut(p) { SessionStore(ctx, p) } } },
    ) { System.currentTimeMillis() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class FakeLink(val msgs: List<AgentMessage>) : AgentLink {
        override fun send(frame: ByteArray) {}
        override fun messages(): Flow<AgentMessage> = flow { msgs.forEach { emit(it) } }
        override fun close() {}
    }

    private fun controller(gate: CompletableDeferred<Unit>, daemon: Result<Int>, link: AgentLink) = SessionController(
        scope, recorder, { gate.await(); "1.0" to FilterSet(emptyList(), emptyList()) },
        { _, _, _ -> daemon }, { link },
    )

    private suspend fun awaitState(c: SessionController, pkg: String, st: SessionState): LiveSession =
        withTimeout(5_000) {
            while (c.live.value[pkg]?.state != st) delay(10)
            c.live.value[pkg]!!
        }

    @Test fun startingThenFailedOnDaemonError() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val c = controller(gate, Result.failure(RuntimeException("not-enabled")), FakeLink(emptyList()))
        c.launch("com.f", false)
        assertEquals(SessionState.STARTING, c.live.value["com.f"]!!.state)
        gate.complete(Unit)
        assertEquals("daemon: not-enabled", awaitState(c, "com.f", SessionState.FAILED).error)
    }

    @Test fun recordingThenEndedOnStreamEnd() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val msgs = listOf(AgentMessage.Enter(1, 1, 0, 1, listOf(WireValue.IntV(1))))
        val c = controller(gate, Result.success(7), FakeLink(msgs))
        c.launch("com.e", true)
        assertEquals(SessionState.STARTING, c.live.value["com.e"]!!.state)
        gate.complete(Unit)
        val s = awaitState(c, "com.e", SessionState.ENDED)
        assertEquals(1L, s.eventCount)
        assertTrue(s.capturing)
    }

    @Test fun autoBrakeSendsStopOnceAndSetsNotice() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val link = object : AgentLink {
            override fun send(frame: ByteArray) { sent.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow {
                repeat(14) { i ->
                    emit(AgentMessage.Enter(i.toLong(), 1, 0, 1, emptyList()))
                    emit(AgentMessage.Exit(i.toLong(), 1, 0, 1, false, WireValue.Void))
                    delay(300) // > FLUSH_MS: un lote (y una muestra) por vuelta
                }
            }
            override fun close() {}
        }
        val fake = AtomicLong(0)
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _ -> Result.success(9) }, { link },
            clock = { fake.addAndGet(250) }, newBrake = { AutoBrake(limitPerSec = 1, sustainMs = 2000) },
        )
        c.launch("com.brake", true)
        val s = awaitState(c, "com.brake", SessionState.ENDED)
        assertEquals(1, sent.count { it.contentEquals(Commands.stop()) })
        assertFalse(s.capturing)
        assertTrue(s.notice!!.startsWith("Captura pausada automáticamente ("))
    }
}
