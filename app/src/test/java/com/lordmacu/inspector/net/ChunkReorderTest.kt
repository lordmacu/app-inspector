package com.lordmacu.inspector.net

import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkReorderTest {
    private fun r(window: Long = 50, maxHeld: Int = 1024) =
        ChunkReorder<Pair<Long, Long>>(window, { it.first }, { it.second }, maxHeld)

    @Test fun releasesInTsOrderAfterTheWindow() {
        val q = r()
        assertEquals(emptyList<Pair<Long, Long>>(), q.offer(2L to 1L))
        assertEquals(emptyList<Pair<Long, Long>>(), q.offer(1L to 1L))
        assertEquals(listOf(1L to 1L, 2L to 1L), q.offer(60L to 1L).let { it }.take(2))
        assertEquals(listOf(60L to 1L), q.flush())
    }

    @Test fun tiesKeepArrivalOrderAndWindowZeroPassesThrough() {
        val q = r()
        q.offer(5L to 1L); q.offer(5L to 1L)
        assertEquals(2, q.flush().size)
        assertEquals(listOf(7L to 1L), r(0).offer(7L to 1L))
    }

    @Test fun memoryIsBounded() {
        val q = r(window = Long.MAX_VALUE, maxHeld = 3)
        for (i in 0 until 100) q.offer(1L to 1L)
        assertTrue(q.pending <= 3)
    }

    // ---- por NetDump: DATA (ts=2) llega antes que HEADERS (ts=1) ----
    private val defs = mapOf(1 to HookDef(1, "net", "tls.write"), 2 to HookDef(2, "net", "tls.read"))
    private fun hook(id: Int, ts: Long, data: ByteArray) =
        Hook(ts, 1, id, 0, 9, listOf(WireValue.Bytes(data, false, data.size.toLong())))

    @Test fun h2DataBeforeHeadersDecodesAfterReorder() {
        val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()
        val reqH = h2Frame(1, 4, 3, hpackLiterals(listOf(":method" to "POST", ":path" to "/echo", ":scheme" to "https", ":authority" to "h")))
        val reqD = h2Frame(0, 1, 3, "{\"n\":42}".toByteArray())
        val respH = h2Frame(1, 5, 3, hpackLiterals(listOf(":status" to "200")))
        val d = NetDump()
        val out = ArrayList<String>()
        for (h in listOf(hook(1, 100, preface), hook(1, 102, reqD), hook(1, 101, reqH), hook(2, 103, respH))) out += d.hook(h, defs)
        out += d.finish()
        val line = out.single { it.contains("POST") }
        assertTrue(line, line.contains("pedido: \"{\"n\":42}\"") && line.contains("HTTP/2") && !line.contains("TRUNCADO"))
    }

    // Sobre el tope (32 MB) por CUERPOS de streams abiertos: suelta los más grandes y sigue (antes pasaba la conexión a RAW para
    // siempre). Lo que sigue rompiendo es lo que no se puede soltar sin perder sincronía (CONTINUATION, ver Round2Test).
    @Test fun h2DecoderShedsBodiesInsteadOfBreakingOverCap() {
        val dec = Http2Decoder(1, true)
        dec.feed(true, "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(), 1, false)
        val data = ByteArray(16384)
        for (sid in 1..13 step 2) { // 7 streams abiertos sin END_STREAM, 8 MB cada uno (tope por cuerpo) > 32 MB
            dec.feed(true, h2Frame(1, 4, sid, hpackLiterals(listOf(":method" to "POST", ":path" to "/y", ":scheme" to "https", ":authority" to "h"))), 2, false)
            for (i in 0 until 512) { if (dec.broken) break; dec.feed(true, h2Frame(0, 0, sid, data), 3, false) }
        }
        assertFalse(dec.broken)
    }

    @Test fun orphanDataExpiresAfterRstStream() {
        val dec = Http2Decoder(1, true)
        dec.feed(true, "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(), 1, false)
        for (i in 0 until 200) dec.feed(true, h2Frame(0, 0, 5, byteArrayOf(1)), 2L + i, false) // más que MAX_PENDING (64)
        dec.feed(true, h2Frame(3, 0, 5, ByteArray(4)), 300, false)   // RST_STREAM libera el stream 5
        val reqH = h2Frame(1, 5, 7, hpackLiterals(listOf(":method" to "GET", ":path" to "/y", ":scheme" to "https", ":authority" to "h")))
        val respH = h2Frame(1, 5, 7, hpackLiterals(listOf(":status" to "200")))
        // si el hueco no se hubiera liberado, este DATA (stream 7) se perdería por el tope
        dec.feed(true, h2Frame(0, 1, 7, "z".toByteArray()), 301, false)
        dec.feed(true, reqH, 302, false)
        val out = dec.feed(false, respH, 303, false)
        assertEquals("z", String((out.single() as HttpExchange).reqBody))
    }

    @Test fun h2DecoderHoldsDataWithoutHeadersUntilTheyArrive() {
        val dec = Http2Decoder(1, true)
        val reqH = h2Frame(1, 4, 3, hpackLiterals(listOf(":method" to "POST", ":path" to "/x", ":scheme" to "https", ":authority" to "h")))
        val reqD = h2Frame(0, 1, 3, "abc".toByteArray())
        val respH = h2Frame(1, 5, 3, hpackLiterals(listOf(":status" to "200")))
        val out = ArrayList<NetItem>()
        out += dec.feed(true, "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(), 1, false)
        out += dec.feed(true, reqD, 2, false)
        out += dec.feed(true, reqH, 3, false)
        out += dec.feed(false, respH, 4, false)
        val ex = out.single() as HttpExchange
        assertEquals("abc", String(ex.reqBody))
        assertTrue(!ex.truncated)
    }
}
