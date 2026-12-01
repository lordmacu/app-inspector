package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetFeedTest {
    private val defs = mapOf(
        1 to HookDef(1, "net", "tls.write"),
        2 to HookDef(2, "net", "tls.read"),
        3 to HookDef(3, "net", "socket.write"),
        4 to HookDef(4, "net", "socket.read"),
        5 to HookDef(5, "log", "Log.println"),
        6 to HookDef(6, "sql", "SQLiteSession.execute"),
        7 to HookDef(7, "prefs", "put"),
        8 to HookDef(8, "net", "udp.send"),
    )

    private fun bytes(s: String, trunc: Boolean = false, total: Int = s.length) =
        WireValue.Bytes(s.toByteArray(), trunc, total)

    private fun hook(id: Int, phase: Int, obj: Long, vararg v: WireValue) = Hook(1000, 1, id, phase, obj, v.toList())

    @Test fun `escritura TLS es saliente y cifrada, lectura entrante`() {
        val w = HookToNetChunk.map(hook(1, 0, 77, bytes("GET /")), defs[1])!!
        assertTrue(w.chunk.outgoing); assertTrue(w.chunk.tls); assertEquals(77L, w.chunk.connId)
        val r = HookToNetChunk.map(hook(2, 1, 77, bytes("HTTP/1.1 200 OK")), defs[2])!!
        assertFalse(r.chunk.outgoing); assertTrue(r.chunk.tls)
    }

    @Test fun `socket plano no es tls y la fase equivocada se ignora`() {
        val w = HookToNetChunk.map(hook(3, 0, 5, bytes("x")), defs[3])!!
        assertFalse(w.chunk.tls)
        assertNull(HookToNetChunk.map(hook(3, 1, 5, bytes("x")), defs[3]))   // escritura en retorno
        assertNull(HookToNetChunk.map(hook(4, 0, 5, bytes("x")), defs[4]))   // lectura en entrada
        assertNull(HookToNetChunk.map(hook(5, 0, 5, bytes("x")), defs[5]))   // otra categoría
        assertNull(HookToNetChunk.map(hook(3, 0, 5), defs[3]))               // sin bytes
        assertNull(HookToNetChunk.map(hook(3, 0, 5, bytes("x")), null))      // sin definición
    }

    @Test fun `marca de truncado y largo original`() {
        val m = HookToNetChunk.map(hook(1, 0, 1, bytes("ab", trunc = true, total = 100000)), defs[1])!!
        assertTrue(m.truncated); assertEquals(100000, m.origLen)
    }

    private fun httpRows(conn: Long, startSeq: Long, path: String): List<HookRow> = listOf(
        HookRow(startSeq, hook(3, 0, conn, bytes("GET $path HTTP/1.1\r\nHost: h\r\n\r\n"))),
        HookRow(startSeq + 1, hook(4, 1, conn, bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi"))),
    )

    @Test fun `feed de ganchos sinteticos da items en orden`() {
        val s = NetState()
        assertTrue(s.ingest(httpRows(1, 1, "/a") + httpRows(2, 3, "/b"), defs))
        val ex = s.entries.map { it.item }.filterIsInstance<HttpExchange>()
        assertEquals(2, ex.size)
        assertTrue(ex[0].url.endsWith("/a")); assertTrue(ex[1].url.endsWith("/b"))
        assertEquals(listOf(1L, 2L), s.entries.map { it.id })
    }

    @Test fun `tope de 500 items`() {
        val s = NetState()
        for (i in 0 until 600) s.ingest(httpRows(i.toLong() + 1, i * 2L + 1, "/p$i"), defs)
        assertEquals(500, s.entries.size)
        assertTrue((s.entries.last().item as HttpExchange).url.endsWith("/p599"))
        assertTrue((s.entries.first().item as HttpExchange).url.endsWith("/p100"))
    }

    @Test fun `udp crudo y fragmentos partidos`() {
        val s = NetState()
        s.ingest(listOf(HookRow(1, hook(8, 0, 9, WireValue.Bytes(byteArrayOf(1, 2, 3), false, 3)))), defs)
        assertTrue(s.entries.single().item is RawChunk)
        // Petición partida en dos lecturas.
        val s2 = NetState()
        s2.ingest(listOf(HookRow(1, hook(3, 0, 3, bytes("GET /x HTTP/1.1\r\nHo")))), defs)
        assertTrue(s2.entries.isEmpty())
        s2.ingest(listOf(
            HookRow(2, hook(3, 0, 3, bytes("st: h\r\n\r\n"))),
            HookRow(3, hook(4, 1, 3, bytes("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))),
        ), defs)
        assertNotNull(s2.entries.single().item as? HttpExchange)
    }

    @Test fun `mezcla de eventos excluye red y respeta tope`() {
        val rows = (1L..10L).map { HookRow(it, hook(if (it % 2 == 0L) 3 else 5, 0, 0)) }
        val m = mergeEventWindow(emptyList(), rows, defs, window = 3)
        assertEquals(listOf(5L, 7L, 9L), m.map { it.seq })
    }

    @Test fun `una linea por categoria`() {
        fun line(id: Int, vararg v: WireValue) = NetFormat.eventLine(hook(id, 0, 0, *v), defs)
        assertEquals("I/Tag: hola", line(5, WireValue.IntV(4), WireValue.Str("Tag", false), WireValue.Str("hola", false)))
        assertEquals("SQL SELECT 1  args=a, 2", line(6, WireValue.Str("SELECT 1", false), WireValue.Str("a", false), WireValue.IntV(2)))
        assertEquals("put k=v", line(7, WireValue.Str("k", false), WireValue.Str("v", false)))
    }

    @Test fun `json con sangria y hex`() {
        assertEquals("{\n  \"a\": 1,\n  \"b\": [\n    true,\n    {}\n  ]\n}", NetFormat.prettyJson("""{"a":1,"b":[true,{}]}"""))
        assertNull(NetFormat.prettyJson("{no"))
        assertTrue(NetFormat.hex(byteArrayOf(0, 65, 0x7f)).contains("00 41 7f"))
        val body = NetFormat.bodyText(listOf("Content-Type" to "application/json"), """{"x":"a,b"}""".toByteArray())
        assertEquals("{\n  \"x\": \"a,b\"\n}", body)
        assertTrue(NetFormat.bodyText(emptyList(), byteArrayOf(0, 1, 2, -1)).startsWith("(binario"))
    }
}
