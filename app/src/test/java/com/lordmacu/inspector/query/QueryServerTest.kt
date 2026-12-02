package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
class QueryServerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val calls = ArrayList<String>()
    private val handlers = object : QueryHandlers(ctx, snapshotter = { null }) {
        override fun screen(pkg: String): ByteArray { calls += "screen $pkg"; return "{}".toByteArray() }
        override fun ui(pkg: String): ByteArray = throw QueryException("la app $pkg no está en pantalla")
    }
    private val server = QueryServer(handlers, ownUid = 10_100)

    private fun run(uid: Int, req: String): Pair<String, Int> {
        val inp = ByteArrayInputStream(req.toByteArray()); val out = ByteArrayOutputStream()
        server.handle(uid, inp, out)
        return String(out.toByteArray()) to inp.available()
    }

    @Test fun rootAndOwnUidAreServed() {
        assertEquals("ok 2\n{}", run(0, "screen com.x\n").first)
        assertEquals("ok 2\n{}", run(10_100, "screen com.x\n").first)
        assertEquals("err la app com.x no está en pantalla\n", run(0, "ui com.x\n").first)
    }

    @Test fun otherUidIsRejectedWithoutReading() {
        val (reply, left) = run(10_999, "screen com.x\n")
        assertEquals("", reply); assertEquals(13, left); assertTrue(calls.isEmpty())
    }

    @Test fun overlongLineGetsNoAnswerAndNeverReachesHandlers() {
        assertEquals("", run(0, "screen " + "a".repeat(600) + "\n").first)
        assertEquals("", run(0, "x".repeat(QueryProtocol.MAX_LINE) + "\n").first)  // 512 sin salto: ya pasa del tope
        assertTrue(calls.isEmpty())
        assertEquals("err pedido no válido\n", run(0, "rm -rf /\n").first)
    }

    @Test fun fifthConcurrentConnectionIsRefused() {
        assertTrue((1..4).all { server.tryEnter() })
        assertFalse(server.tryEnter())
        server.leave()
        assertTrue(server.tryEnter())
    }

    @Test fun busyNameIsRetriedUntilStopAndWarnsOnce() {
        val srv = QueryServer(handlers, ownUid = 10_100, retryMs = 1)
        var opens = 0; var busy = 0
        val t = Thread { srv.run({ busy++ }) { if (++opens == 25) srv.stop(); throw java.io.IOException("Address already in use") } }
        t.start(); t.join(5_000)
        assertFalse(t.isAlive)
        assertEquals(25, opens)  // reintenta mientras otro tiene el nombre y se detiene con stop()
        assertEquals(1, busy)    // un solo aviso, tras ~5 s (10 intentos) ocupado
    }
}
