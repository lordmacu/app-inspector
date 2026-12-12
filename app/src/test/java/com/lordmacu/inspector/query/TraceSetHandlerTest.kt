package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.service.AgentRpc
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.coroutines.EmptyCoroutineContext

@RunWith(RobolectricTestRunner::class)
class TraceSetHandlerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val handlers = QueryHandlers(ctx, snapshotter = { null })
    private fun rpc(send: (ByteArray) -> Unit) = AgentRpc(send, CoroutineScope(EmptyCoroutineContext), io = EmptyCoroutineContext)

    // El escenario que motiva el feature: la app colapsa bajo traza y el socket muere mientras el usuario manda trace-set.
    @Test fun deadSocketGivesSpanishErrorNotInternal() {
        val dead = rpc { throw IllegalStateException("no conectado") }
        try { handlers.traceSend(dead, QueryRequest.TraceSet("com.x", true, emptyList(), emptyList())); fail("debía lanzar QueryException") }
        catch (e: QueryException) { assertTrue(e.message, e.message!!.contains("desconect")) }
    }

    // Agente que no lee: la escritura al socket se queda bloqueada. El handler debe soltarse al vencer el plazo
    // (antes withTimeoutOrNull no podía cortar la escritura bloqueante y el hilo del handler quedaba colgado igual).
    @Test fun blockedSocketWriteDoesNotHangTheHandler() {
        val release = java.util.concurrent.CountDownLatch(1)
        val stuck = rpc { release.await() }
        val t0 = System.nanoTime()
        try { handlers.traceSend(stuck, QueryRequest.TraceSet("com.x", true, emptyList(), emptyList()), timeoutMs = 300); fail("debía lanzar QueryException") }
        catch (e: QueryException) { assertTrue(e.message, e.message!!.contains("no respondió")) }
        finally { release.countDown() }
        assertTrue("el handler vuelve al vencer el plazo", (System.nanoTime() - t0) / 1_000_000 < 3_000)
    }

    @Test fun sendsFramesAndReportsSent() {
        val sent = ArrayList<ByteArray>()
        val j = String(handlers.traceSend(rpc { sent += it }, QueryRequest.TraceSet("com.x", false, emptyList(), listOf("io.a."))))
        assertEquals(2, sent.size)  // stop + filters
        assertTrue(j, j.contains("\"on\":false") && j.contains("\"exclude\":[\"io.a.\"]") && j.contains("\"sent\":true"))
    }
}
