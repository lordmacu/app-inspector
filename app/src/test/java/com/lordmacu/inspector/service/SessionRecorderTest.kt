package com.lordmacu.inspector.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class SessionRecorderTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val stores = HashMap<String, SessionStore>()
    private fun storeFor(pkg: String) = synchronized(stores) { stores.getOrPut(pkg) { SessionStore(ctx, pkg) } }
    private val rec = SessionRecorder(::storeFor) { System.currentTimeMillis() }

    private fun events(n: Int, base: Long = 1): List<AgentMessage> = (0 until n).flatMap {
        listOf(
            AgentMessage.Enter(base + it, 1, 0, 1, listOf(WireValue.IntV(it))),
            AgentMessage.Exit(base + it, 1, 0, 1, false, WireValue.Void),
        )
    }

    @Test fun recordsFullSession() = runBlocking {
        val msgs = listOf(AgentMessage.Hello(1, 5, "com.x", true), AgentMessage.MethodDef(1, "La;", "m", "()V")) +
            events(1000) + AgentMessage.Dropped(7)
        var last: LiveSession? = null
        rec.record("com.x", "1.0", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        val s = storeFor("com.x").sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(7L, s.dropped)
        assertEquals(2000, storeFor("com.x").events(s.id, 0, 5000).size)
        assertEquals(2000, last!!.eventCount)
    }

    @Test fun closesSessionOnException() = runBlocking {
        val f = flow<AgentMessage> { events(5).forEach { emit(it) }; throw IOException("boom") }
        try { rec.record("com.err", "1.0", 5, f) {} } catch (_: IOException) {}
        val s = storeFor("com.err").sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(10, storeFor("com.err").events(s.id, 0, 100).size)
    }

    @Test fun cancellationClosesSession() = runBlocking {
        val f = flow<AgentMessage> { events(3).forEach { emit(it) }; kotlinx.coroutines.awaitCancellation() }
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { rec.record("com.c", "1", 3, f) {} }
        kotlinx.coroutines.delay(400)
        job.cancelAndJoin()
        val s = storeFor("com.c").sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(6, storeFor("com.c").events(s.id, 0, 100).size)
    }

    @Test fun concurrentRecordsStayIsolated() = runBlocking {
        fun f(n: Int): Flow<AgentMessage> = flow { events(n).forEach { emit(it) } }
        listOf(
            async(kotlinx.coroutines.Dispatchers.Default) { rec.record("com.a", "1", 1, f(30)) {} },
            async(kotlinx.coroutines.Dispatchers.Default) { rec.record("com.b", "1", 2, f(10)) {} },
        ).awaitAll()
        val a = storeFor("com.a"); val b = storeFor("com.b")
        assertEquals(60, a.events(a.sessions().single().id, 0, 1000).size)
        assertEquals(20, b.events(b.sessions().single().id, 0, 1000).size)
    }
}
