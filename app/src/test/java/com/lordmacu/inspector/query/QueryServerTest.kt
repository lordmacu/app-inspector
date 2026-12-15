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
        override fun snapshot(pkg: String): ByteArray = throw QueryException("no hay sesión grabando de $pkg")
        override fun follow(pkg: String, session: Long?, hash: Int?, method: String?): ByteArray { calls += "follow $pkg $session $hash $method"; return "{}".toByteArray() }
        override fun sessions(pkg: String): ByteArray { calls += "sessions $pkg"; return "[]".toByteArray() }
        override fun exceptions(pkg: String, session: Long?): ByteArray { calls += "exceptions $pkg $session"; return "{}".toByteArray() }
        override fun launch(pkg: String, trace: Boolean, traceMain: Boolean, nativeTls: Boolean, memCap: String, late: Boolean, procs: List<String>, webviewDbg: Boolean): ByteArray { calls += "launch $pkg $trace"; return "{}".toByteArray() }
        override fun memory(req: QueryRequest.MemoryQuery): ByteArray { calls += "memory $req"; return "{}".toByteArray() }
        override fun shot(pkg: String, id: Long): ByteArray { calls += "shot $pkg $id"; return byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 0) }
    }

    @Test fun snapshotAndShotAreDispatched() {
        assertEquals("err no hay sesión grabando de com.x\n", run(0, "snapshot com.x\n").first)
        val out = ByteArrayOutputStream()
        server.handle(0, ByteArrayInputStream("shot com.x 7\n".toByteArray()), out)
        val b = out.toByteArray()
        assertEquals("ok 3\n", String(b, 0, 5))
        assertEquals(listOf<Byte>(0x89.toByte(), 'P'.code.toByte(), 0), b.drop(5))  // bytes tal cual, sin pasar por texto
        assertEquals(listOf("shot com.x 7"), calls)
        assertEquals("err pedido no válido\n", run(0, "shot com.x abc\n").first)
    }
    private val server = QueryServer(handlers, ownUid = 10_100)

    private fun run(uid: Int, req: String): Pair<String, Int> {
        val inp = ByteArrayInputStream(req.toByteArray()); val out = ByteArrayOutputStream()
        server.handle(uid, inp, out)
        return String(out.toByteArray()) to inp.available()
    }

    @Test fun followSessionsExceptionsAndLaunchAreDispatched() {
        run(0, "follow com.x live -5\n"); run(0, "follow com.x 3 --method a.B.m --ret\n")
        run(0, "sessions com.x\n"); run(0, "exceptions com.x 4\n"); run(0, "exceptions com.x live\n"); run(0, "launch com.x 1\n")
        assertEquals(
            listOf("follow com.x null -5 null", "follow com.x 3 null a.B.m", "sessions com.x", "exceptions com.x 4", "exceptions com.x null", "launch com.x true"),
            calls,
        )
    }

    @Test fun memoryCommandsAreDispatchedAndBadHexIsExplained() {
        assertEquals("ok 2\n{}", run(0, "heap com.x com.x.A --max 3\n").first)
        assertEquals(listOf("memory Heap(pkg=com.x, cls=com.x.A, max=3, sub=false)"), calls)
        assertTrue(run(0, "heap-text com.x 6g --hex\n").first.startsWith("err Hex inválido"))
        assertEquals(1, calls.size)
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
        assertEquals("err pedido demasiado largo (máx. 512)\n", run(0, "screen " + "a".repeat(600) + "\n").first)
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

    @Test fun acceptsUid0And2000AndOwn() {
        for (u in listOf(0, 2000, 10_100)) assertEquals("ok 2\n{}", run(u, "screen com.x\n").first)
    }

    @Test fun rejectsOtherUid() {
        for (u in listOf(1000, 2001, 10_999, -1)) assertEquals("", run(u, "screen com.x\n").first)
        assertTrue(calls.isEmpty())
    }

    @Test fun legacyLinesStay512ButNewCommandsTake4096() {
        assertEquals("err pedido demasiado largo (máx. 512)\n", run(0, "screen com." + "a".repeat(520) + "\n").first)
        // pasa de 512 y aun así llega al parser (tope 4096): responde, no se corta en silencio
        assertEquals("err pedido no válido\n", run(0, "allow-call com.x on " + "a".repeat(600) + "\n").first)
    }

    @Test fun lineBoundary4095And4096() {
        assertEquals("err pedido no válido\n", run(0, "apps " + "a".repeat(4095 - 5) + "\n").first)  // 4095 + salto: cabe
        assertEquals("", run(0, "apps " + "a".repeat(4096 - 5) + "\n").first)  // 4096 sin salto: pasa del tope
    }

    @Test fun readLineDecodesUtf8() {
        val line = server.readLine(ByteArrayInputStream("x \"ñandú caña\"\n".toByteArray(Charsets.UTF_8)))
        assertEquals(listOf("x", "ñandú caña"), QueryProtocol.tokenize(line!!))
    }

    @Test fun allowCallRefusesUnknownApp() {
        assertEquals("err app no instalada: com.fantasma.nada\n", run(0, "allow-call com.fantasma.nada on\n").first)
        assertEquals("err pedido no válido\n", run(0, "allow-call com." + "a".repeat(260) + " on\n").first)
    }
}
