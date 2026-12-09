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

    @Test fun sendsFramesAndReportsSent() {
        val sent = ArrayList<ByteArray>()
        val j = String(handlers.traceSend(rpc { sent += it }, QueryRequest.TraceSet("com.x", false, emptyList(), listOf("io.a."))))
        assertEquals(2, sent.size)  // stop + filters
        assertTrue(j, j.contains("\"on\":false") && j.contains("\"exclude\":[\"io.a.\"]") && j.contains("\"sent\":true"))
    }
}
