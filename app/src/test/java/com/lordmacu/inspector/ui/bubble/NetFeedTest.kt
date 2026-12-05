package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetChunk
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.cat
import com.lordmacu.inspector.net.wsFrame
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val DEFS = mapOf(
    1 to HookDef(1, "net", "tls.write"),
    2 to HookDef(2, "net", "tls.read"),
    3 to HookDef(3, "net", "socket.write"),
    4 to HookDef(4, "net", "socket.read"),
    5 to HookDef(5, "log", "Log.println"),
    6 to HookDef(6, "sql", "SQLiteSession.execute"),
    7 to HookDef(7, "prefs", "put"),
    8 to HookDef(8, "net", "udp.send"),
    9 to HookDef(9, "net", "NativeCrypto.SSL_read"),
    10 to HookDef(10, "net", "weird.thing"),
    11 to HookDef(11, "exception", "thrown"),
    12 to HookDef(12, "intent", "startActivity"),
    13 to HookDef(13, "crypto", "Cipher.doFinal"),
    14 to HookDef(14, "dex", "DexClassLoader.<init>"),
    15 to HookDef(15, "net", "net.conn"),
    16 to HookDef(16, "net", "engine.wrap"),
    17 to HookDef(17, "net", "tcp.write"),
    135 to HookDef(135, "net", "tls.native.write"),
    136 to HookDef(136, "net", "tls.native.read"),
)

private fun bytes(s: String, trunc: Boolean = false, total: Int = s.length) = WireValue.Bytes(s.toByteArray(), trunc, total.toLong())
private fun hook(id: Int, phase: Int, obj: Long, vararg v: WireValue, ts: Long = 1000) = Hook(ts, 1, id, phase, obj, v.toList())
private fun hb(id: Int, phase: Int, obj: Long, b: ByteArray, ts: Long = 1000) =
    hook(id, phase, obj, WireValue.Bytes(b, false, b.size.toLong()), ts = ts)

class NetFeedTest {
    private val defs = DEFS

    @Test fun `escritura TLS es saliente y cifrada, lectura entrante`() {
        val w = HookToNetChunk.map(hook(1, 0, 77, bytes("GET /")), defs[1])!!
        assertTrue(w.chunk.outgoing); assertTrue(w.chunk.tls); assertEquals(77L, w.chunk.connId)
        val r = HookToNetChunk.map(hook(2, 1, 77, bytes("HTTP/1.1 200 OK")), defs[2])!!
        assertFalse(r.chunk.outgoing); assertTrue(r.chunk.tls)
    }

    @Test fun `TLS nativo (BoringSSL) sale como peticion HTTP sin net conn`() {
        val w = HookToNetChunk.map(hook(135, 0, 0x7f00, bytes("GET /x HTTP/1.1\r\nHost: h\r\n\r\n")), defs[135])!!
        assertTrue(w.chunk.outgoing); assertTrue(w.chunk.tls)
        val s = NetState(reorderNs = 0)
        s.ingest(listOf(
            HookRow(1, hook(135, 0, 0x7f00, bytes("GET /x HTTP/1.1\r\nHost: h\r\n\r\n"), ts = 1)),
            HookRow(2, hook(136, 1, 0x7f00, bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"), ts = 2)),
        ), defs)
        val ex = s.entries.map { it.item }.filterIsInstance<HttpExchange>()
        assertEquals(1, ex.size); assertTrue(ex[0].url.endsWith("/x")); assertTrue(s.entries[0].tls)
    }

    @Test fun `socket plano no es tls y los bytes se toman de la fase que los traiga`() {
        val w = HookToNetChunk.map(hook(3, 0, 5, bytes("x")), defs[3])!!
        assertFalse(w.chunk.tls)
        // Escrituras ByteBuffer (NIO, engine.wrap) traen lo consumido en el retorno: siguen siendo salientes.
        val nio = HookToNetChunk.map(hook(17, 1, 5, bytes("GET /")), defs[17])!!
        assertTrue(nio.chunk.outgoing); assertFalse(nio.chunk.tls)
        assertFalse(HookToNetChunk.map(hook(4, 0, 5, bytes("x")), defs[4])!!.chunk.outgoing)
        assertNull(HookToNetChunk.map(hook(5, 0, 5, bytes("x")), defs[5]))
        assertNull(HookToNetChunk.map(hook(3, 0, 5), defs[3]))
        assertNull(HookToNetChunk.map(hook(3, 0, 5, bytes("x")), null))
    }

    @Test fun `engine es tls en claro y net conn no es trafico`() {
        val e = HookToNetChunk.map(hook(16, 1, 4, bytes("GET /")), defs[16])!!
        assertTrue(e.chunk.tls); assertTrue(e.chunk.outgoing)
        assertTrue(HookToNetChunk.recognizes(defs[15]!!))
        assertNull(HookToNetChunk.map(hook(15, 0, 4, WireValue.Str("h", false), WireValue.IntV(1), WireValue.BoolV(true)), defs[15]))
        val c = HookToNetChunk.conn(hook(15, 0, 4, WireValue.Str("raw.githubusercontent.com", false), WireValue.IntV(443),
            WireValue.BoolV(true)), defs[15])!!
        assertEquals("raw.githubusercontent.com:443", c.label); assertTrue(c.tls); assertEquals(4L, c.connId)
        assertNull(HookToNetChunk.conn(hook(15, 0, 4, WireValue.Str("", false), WireValue.IntV(-1), WireValue.BoolV(false)),
            defs[15])!!.label)
        assertEquals("[::1]:80", HookToNetChunk.Conn(1, "::1", 80, false).label)
        assertNull(HookToNetChunk.conn(hook(1, 0, 4, bytes("x")), defs[1]))
    }

    @Test fun `la lista muestra host y puerto de net conn y el candado si es tls`() {
        val s = NetState(reorderNs = 0)
        s.ingest(listOf(
            HookRow(1, hook(15, 0, 7, WireValue.Str("api.example.com", false), WireValue.IntV(8443), WireValue.BoolV(true))),
            HookRow(2, hook(4, 1, 7, WireValue.Bytes(byteArrayOf(1, 2, 3), false, 3L))),
            HookRow(3, hook(8, 0, 9, bytes("udp"))),
        ), defs)
        assertEquals(2, s.entries.size)
        val raw = s.entries[0]
        assertEquals("api.example.com:8443", raw.peer); assertTrue(raw.tls)
        val line = NetFormat.entryLine(raw)
        assertTrue(line, line.startsWith("🔒 ") && line.contains("api.example.com:8443"))
        // Sin net.conn: sigue el "conexión #id".
        assertTrue(NetFormat.entryLine(s.entries[1]).contains("conexión #9"))
    }

    @Test fun `nombres variantes de conscrypt y desconocidos`() {
        assertTrue(HookToNetChunk.map(hook(9, 1, 1, bytes("x")), defs[9])!!.chunk.tls)
        assertTrue(HookToNetChunk.recognizes(HookDef(20, "net", "ConscryptEngine.unwrap")))
        assertTrue(HookToNetChunk.map(hook(20, 1, 1, bytes("x")), HookDef(20, "net", "ConscryptEngine.unwrap"))!!.chunk.tls)
        assertFalse(HookToNetChunk.recognizes(defs[10]!!))
        assertNull(HookToNetChunk.map(hook(10, 0, 1, bytes("x")), defs[10]))
    }

    @Test fun `marca de truncado y largo original`() {
        val m = HookToNetChunk.map(hook(1, 0, 1, bytes("ab", trunc = true, total = 100000)), defs[1])!!
        assertTrue(m.truncated); assertEquals(100000, m.origLen)
    }

    private fun httpRows(conn: Long, startSeq: Long, path: String, ts: Long = 1000): List<HookRow> = listOf(
        HookRow(startSeq, hook(3, 0, conn, bytes("GET $path HTTP/1.1\r\nHost: h\r\n\r\n"), ts = ts)),
        HookRow(startSeq + 1, hook(4, 1, conn, bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi"), ts = ts)),
    )

    @Test fun `feed de ganchos sinteticos da items en orden`() {
        val s = NetState(reorderNs = 0)
        assertTrue(s.ingest(httpRows(1, 1, "/a") + httpRows(2, 3, "/b"), defs))
        val ex = s.entries.map { it.item }.filterIsInstance<HttpExchange>()
        assertEquals(2, ex.size)
        assertTrue(ex[0].url.endsWith("/a")); assertTrue(ex[1].url.endsWith("/b"))
        assertEquals(listOf(1L, 2L), s.entries.map { it.id })
    }

    @Test fun `keep-alive con dos peticiones en la misma conexion`() {
        val s = NetState(reorderNs = 0)
        s.ingest(httpRows(1, 1, "/a") + httpRows(1, 3, "/b"), defs)
        assertEquals(2, s.entries.size)
    }

    @Test fun `tope de 500 items incluyendo websocket`() {
        val s = NetState(reorderNs = 0)
        for (i in 0 until 600) s.ingest(httpRows(i.toLong() + 1, i * 2L + 1, "/p$i"), defs)
        assertEquals(500, s.entries.size)
        assertTrue((s.entries.last().item as HttpExchange).url.endsWith("/p599"))
        assertTrue((s.entries.first().item as HttpExchange).url.endsWith("/p100"))
    }

    @Test fun `tope por bytes`() {
        val s = NetState(maxBytes = 5_000, reorderNs = 0)
        val big = "x".repeat(2000)
        for (i in 0 until 10) {
            s.ingest(listOf(
                HookRow(i * 2L + 1L, hook(3, 0, i + 1L, bytes("GET /$i HTTP/1.1\r\nHost: h\r\n\r\n"))),
                HookRow(i * 2L + 2L, hook(4, 1, i + 1L, bytes("HTTP/1.1 200 OK\r\nContent-Length: 2000\r\n\r\n$big"))),
            ), defs)
        }
        assertTrue(s.entries.size in 1..3)
        assertTrue((s.entries.last().item as HttpExchange).url.endsWith("/9"))
    }

    @Test fun `las filas fijadas o que casan una regla no se evictan`() {
        val pinned = HashSet<Long>()
        val s = NetState(window = 3, reorderNs = 0,
            keep = { it.id in pinned || (it.item as? HttpExchange)?.url?.contains("/keep") == true })
        // Una regla casa /keep (conexión 1); una fija por id (/pin, conexión 2); el resto empuja la ventana de 3.
        s.ingest(httpRows(1, 1, "/keep"), defs)
        s.ingest(httpRows(2, 3, "/pin"), defs)
        pinned += s.entries.first { (it.item as HttpExchange).url.endsWith("/pin") }.id
        for (i in 0 until 10) s.ingest(httpRows(i + 3L, i * 2L + 5, "/p$i"), defs)
        val urls = s.entries.map { (it.item as HttpExchange).url }
        // Sin keep, /keep y /pin (las más viejas) se habrían evictado con la ventana de 3.
        assertTrue("/keep se evictó: $urls", urls.any { it.endsWith("/keep") })
        assertTrue("/pin se evictó: $urls", urls.any { it.endsWith("/pin") })
        // La ventana sí recorta lo no fijado: no quedan las 12 filas.
        assertTrue("sin recorte: $urls", s.entries.size < 12)
    }

    @Test fun `lo retenido tambien tiene tope de bytes`() {
        val s = NetState(window = 100, maxBytes = 5_000, reorderNs = 0, keep = { true })
        val big = "x".repeat(2000)
        for (i in 0 until 10) {
            s.ingest(listOf(
                HookRow(i * 2L + 1L, hook(3, 0, i + 1L, bytes("GET /$i HTTP/1.1\r\nHost: h\r\n\r\n"))),
                HookRow(i * 2L + 2L, hook(4, 1, i + 1L, bytes("HTTP/1.1 200 OK\r\nContent-Length: 2000\r\n\r\n$big"))),
            ), defs)
        }
        val total = s.entries.sumOf { it.size }
        assertTrue("retenido sin tope: $total bytes en ${s.entries.size} filas", total <= 10_000)
        assertTrue((s.entries.last().item as HttpExchange).url.endsWith("/9"))
    }

    @Test fun `con ventana chica la fila fijada sobrevive y la no fijada se evicta`() {
        val pinned = HashSet<Long>()
        val s = NetState(window = 2, reorderNs = 0, keep = { it.id in pinned })
        s.ingest(httpRows(1, 1, "/a"), defs)
        s.ingest(httpRows(2, 3, "/b"), defs)
        pinned += s.entries.first { (it.item as HttpExchange).url.endsWith("/a") }.id
        for (i in 0 until 5) s.ingest(httpRows(i + 3L, i * 2L + 5, "/n$i"), defs)
        val urls = s.entries.map { (it.item as HttpExchange).url }
        assertTrue("/a fijada se evictó: $urls", urls.any { it.endsWith("/a") })
        assertFalse("/b no fijada sobrevivió: $urls", urls.any { it.endsWith("/b") })
    }

    @Test fun `udp crudo y fragmentos partidos`() {
        val s = NetState(reorderNs = 0)
        s.ingest(listOf(HookRow(1, hook(8, 0, 9, WireValue.Bytes(byteArrayOf(0x16, 3, 1), false, 3L)))), defs)
        // UDP nunca se considera cifrado aunque empiece como un registro TLS.
        assertTrue(s.entries.single().item is RawChunk); assertFalse(s.entries.single().encrypted)
        val s2 = NetState(reorderNs = 0)
        s2.ingest(listOf(HookRow(1, hook(3, 0, 3, bytes("GET /x HTTP/1.1\r\nHo")))), defs)
        assertTrue(s2.entries.isEmpty())
        s2.ingest(listOf(
            HookRow(2, hook(3, 0, 3, bytes("st: h\r\n\r\n"))),
            HookRow(3, hook(4, 1, 3, bytes("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))),
        ), defs)
        assertNotNull(s2.entries.single().item as? HttpExchange)
    }

    @Test fun `una fila por conexion websocket con sus mensajes y badge desde el 101`() {
        val s = NetState(reorderNs = 0)
        val req = "GET /ws HTTP/1.1\r\nHost: w\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: x\r\n\r\n".toByteArray()
        val resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray()
        s.ingest(listOf(HookRow(1, hb(3, 0, 5, req)), HookRow(2, hb(4, 1, 5, resp))), defs)
        assertTrue(s.entries.single().ws)   // [WS] inmediato
        s.ingest(listOf(
            HookRow(3, hb(3, 0, 5, wsFrame(1, "ping-ws".toByteArray(), mask = byteArrayOf(1, 2, 3, 4)))),
            HookRow(4, hb(4, 1, 5, wsFrame(1, "pong-ws".toByteArray()))),
        ), defs)
        val e = s.entries.single()
        assertTrue(e.ws)
        assertEquals(listOf("ping-ws", "pong-ws"), e.wsMessages.map { it.text })
        assertTrue(NetFormat.entryLine(e).contains("[WS]"))
        assertTrue(NetFormat.entryLine(e).contains("2 mensajes"))
        assertTrue(wsListText(e.wsMessages).contains("↑ texto: ping-ws"))
        // mensajes WS no expulsan a otros HTTP
        for (i in 0 until 50) s.ingest(listOf(HookRow(10L + i, hb(4, 1, 5, wsFrame(1, "m$i".toByteArray())))), defs)
        assertEquals(1, s.entries.size)
    }

    @Test fun `trafico cifrado en socket se marca y se agrega por conexion`() {
        val s = NetState(reorderNs = 0)
        val rec = byteArrayOf(0x16, 3, 1, 0, 5, 1, 2, 3, 4, 5)
        s.ingest(listOf(
            HookRow(1, hb(3, 0, 42, rec)), HookRow(2, hb(4, 1, 42, rec)), HookRow(3, hb(3, 0, 42, byteArrayOf(0x17, 3, 3, 0, 1, 9))),
        ), defs)
        val e = s.entries.single()
        assertTrue(e.encrypted)
        assertEquals(rec.size.toLong(), e.bytesIn)
        assertEquals(rec.size + 6L, e.bytesOut)
        assertTrue(NetFormat.entryLine(e).contains("cifrado"))
        assertTrue(looksLikeTlsRecord(rec)); assertFalse(looksLikeTlsRecord("GET /".toByteArray()))
        // la capa TLS en claro (otro objId) no se marca como cifrada
        val s2 = NetState(reorderNs = 0)
        s2.ingest(listOf(HookRow(1, hb(1, 0, 7, rec))), defs)
        assertFalse(s2.entries.single().encrypted)
    }

    @Test fun `chunk truncado pasa truncated y origLen al ensamblador y marca la fila cortada`() {
        val m = HookToNetChunk.map(hook(3, 0, 1, bytes("abc", trunc = true, total = 100000)), defs[3])!!
        assertTrue(m.chunk.truncated); assertEquals(100000, m.chunk.origLen)
        val full = HookToNetChunk.map(hook(3, 0, 1, bytes("abc")), defs[3])!!
        assertFalse(full.chunk.truncated); assertEquals(3, full.chunk.origLen)
        val asm = FakeAsm()
        val s = NetState(asm, warn = {}, reorderNs = 0)
        s.ingest(listOf(HookRow(1, hook(3, 0, 1, bytes("abc", trunc = true, total = 100000)))), defs)
        assertTrue(s.entries.single().cut)
        assertEquals(1, s.openConnections)      // ya no se cierra: el ensamblador resincroniza solo
        assertTrue(asm.closed.isEmpty())
    }

    private class FakeAsm(val throwOn: Long = -1) : NetAssembler {
        val closed = ArrayList<Long>()
        override fun feed(chunk: NetChunk): List<NetItem> {
            if (chunk.connId == throwOn) throw IllegalStateException("hpack corrupto")
            return listOf(RawChunk(chunk.connId, chunk.outgoing, chunk.bytes, chunk.ts))
        }
        override fun close(connId: Long): List<NetItem> { closed += connId; return emptyList() }
    }

    @Test fun `el id de un stream gRPC abierto no cambia cuando termina otra peticion`() {
        val listen = HttpExchange(7, "POST", "https://fs/Listen", 200, emptyList(), emptyList(), ByteArray(0), ByteArray(0), 500, 0, true)
        val asm = object : NetAssembler {
            override fun feed(chunk: NetChunk): List<NetItem> = listOf(RawChunk(chunk.connId, chunk.outgoing, chunk.bytes, chunk.ts))
            override fun close(connId: Long): List<NetItem> = emptyList()
            override fun flushOpenGrpc(): List<NetItem> = listOf(listen)
        }
        fun openId(done: Int): Long {  // como netExchanges: estado nuevo por llamada, ingesta y luego lo abierto
            val s = NetState(asm, warn = {}, reorderNs = 0)
            s.ingest((1..done).map { HookRow(it.toLong(), hb(3, 0, it.toLong(), "x".toByteArray(), ts = it * 10L)) }, defs)
            s.flushOpenGrpc()
            return s.entries.single { it.item === listen }.id
        }
        val before = openId(1)
        assertEquals(before, openId(2))            // net-get <id> sigue dando el Listen
        assertTrue(before > 2)                      // y no choca con los ids de lo ya terminado
    }

    @Test fun `un stream gRPC abierto va en su sitio por hora de inicio, no detras de lo mas nuevo`() {
        fun ex(url: String, start: Long, open: Boolean = false) =
            HttpExchange(7, "POST", url, 200, emptyList(), emptyList(), ByteArray(0), ByteArray(0), start, if (open) 0 else start + 1, open)
        val viejo = ex("https://fs/Listen", 15, open = true)
        val nuevo = ex("https://fs/Write", 99, open = true)
        val asm = object : NetAssembler {
            override fun feed(chunk: NetChunk): List<NetItem> = listOf(ex("https://api/${chunk.ts}", chunk.ts))
            override fun close(connId: Long): List<NetItem> = emptyList()
            override fun flushOpenGrpc(): List<NetItem> = listOf(viejo, nuevo)
        }
        val s = NetState(asm, warn = {}, reorderNs = 0)
        s.ingest(listOf(HookRow(1, hb(3, 0, 1, "x".toByteArray(), ts = 10)), HookRow(2, hb(3, 0, 2, "y".toByteArray(), ts = 20))), defs)
        s.flushOpenGrpc()
        assertEquals(listOf("https://api/10", "https://fs/Listen", "https://api/20", "https://fs/Write"), s.entries.map { (it.item as HttpExchange).url })
    }

    @Test fun `con terminadas desordenadas el abierto va por su inicio en la linea de terminaciones`() {
        // A empieza en 100 y termina en 101; B empieza en 10 y termina en 200 (llega después). Un abierto desde 50 va antes de los dos.
        val a = HttpExchange(7, "GET", "https://api/a", 200, emptyList(), emptyList(), ByteArray(0), ByteArray(0), 100, 101, false)
        val b = a.copy(url = "https://api/b", startTs = 10, endTs = 200)
        val open = a.copy(url = "https://fs/Listen", startTs = 50, endTs = 0, truncated = true)
        val asm = object : NetAssembler {
            override fun feed(chunk: NetChunk): List<NetItem> = listOf(if (chunk.ts == 1L) a else b)
            override fun close(connId: Long): List<NetItem> = emptyList()
            override fun flushOpenGrpc(): List<NetItem> = listOf(open)
        }
        val s = NetState(asm, warn = {}, reorderNs = 0)
        s.ingest(listOf(HookRow(1, hb(3, 0, 1, "x".toByteArray(), ts = 1)), HookRow(2, hb(3, 0, 2, "y".toByteArray(), ts = 2))), defs)
        s.flushOpenGrpc()
        assertEquals(listOf("https://fs/Listen", "https://api/a", "https://api/b"), s.entries.map { (it.item as HttpExchange).url })
    }

    @Test fun `dos streams gRPC abiertos que empiezan en el mismo fragmento tienen ids distintos`() {
        // HEADERS de dos streams en una misma escritura: misma conexión y mismo startTs.
        val a = HttpExchange(7, "POST", "https://fs/Listen", 200, emptyList(), emptyList(), ByteArray(0), ByteArray(0), 500, 0, true, streamId = 3)
        val b = a.copy(url = "https://fs/Write", streamId = 5)
        val asm = object : NetAssembler {
            override fun feed(chunk: NetChunk): List<NetItem> = emptyList()
            override fun close(connId: Long): List<NetItem> = emptyList()
            override fun flushOpenGrpc(): List<NetItem> = listOf(a, b)
        }
        val s = NetState(asm, warn = {}, reorderNs = 0)
        s.flushOpenGrpc()
        val ids = s.entries.map { it.id }
        assertEquals(2, ids.toSet().size)
        assertEquals(ids, NetState(asm, warn = {}, reorderNs = 0).also { it.flushOpenGrpc() }.entries.map { it.id })  // estables por llamada
        // si el primero termina, el segundo conserva su id (sale del id de stream, no del orden)
        val only = object : NetAssembler {
            override fun feed(chunk: NetChunk): List<NetItem> = emptyList()
            override fun close(connId: Long): List<NetItem> = emptyList()
            override fun flushOpenGrpc(): List<NetItem> = listOf(b)
        }
        assertEquals(ids[1], NetState(only, warn = {}, reorderNs = 0).also { it.flushOpenGrpc() }.entries.single().id)
    }

    @Test fun `una excepcion del decodificador cierra esa conexion y el feed sigue`() {
        val a = FakeAsm(throwOn = 1)
        val s = NetState(a, warn = {}, reorderNs = 0)
        s.ingest(listOf(HookRow(1, hb(3, 0, 1, "abc".toByteArray())), HookRow(2, hb(3, 0, 2, "def".toByteArray()))), defs)
        assertEquals(listOf(1L), a.closed)
        assertEquals(listOf(2L), s.entries.map { it.connId })
    }

    @Test fun `conexiones inactivas se cierran y las abiertas tienen tope LRU`() {
        val a = FakeAsm()
        val s = NetState(a, maxConns = 3, idleNs = 60_000_000_000L, warn = {}, reorderNs = 0)
        for (c in 1L..5L) s.ingest(listOf(HookRow(c, hb(3, 0, c, "x".toByteArray(), ts = c * 10))), defs)
        assertEquals(3, s.openConnections)
        assertEquals(listOf(1L, 2L), a.closed)
        s.ingest(listOf(HookRow(9, hb(3, 0, 9, "x".toByteArray(), ts = 61_000_000_100L))), defs)
        assertEquals(1, s.openConnections)
        assertTrue(a.closed.containsAll(listOf(3L, 4L, 5L)))
    }

    @Test fun `pendiente al cerrar por inactividad sale como cortado`() {
        val s = NetState(warn = {}, reorderNs = 0)
        s.ingest(listOf(HookRow(1, hook(3, 0, 1, bytes("GET /p HTTP/1.1\r\nHost: h\r\n\r\n"), ts = 1000))), defs)
        assertTrue(s.entries.isEmpty())
        s.ingest(listOf(HookRow(2, hook(3, 0, 2, bytes("GET /q HTTP/1.1\r\nHost: h\r\n\r\n"), ts = 700_000_000_000L))), defs)
        val e = s.entries.single()
        assertTrue(e.cut); assertTrue((e.item as HttpExchange).url.endsWith("/p"))
    }

    @Test fun `nombre net desconocido avisa una sola vez`() {
        val warns = ArrayList<String>()
        val s = NetState(warn = { warns += it }, reorderNs = 0)
        repeat(3) { s.ingest(listOf(HookRow(it + 1L, hb(10, 0, 1, "x".toByteArray()))), defs) }
        assertEquals(1, warns.size)
        assertTrue(s.entries.isEmpty())
    }

    // ---------- fuente falsa ----------

    private class FakeSource(var defsMap: Map<Int, HookDef>) : HookSource {
        val rows = ArrayList<HookRow>()
        val afterSeqs = ArrayList<Long>()
        var examined = 0
        var tails = 0
        var threadCalls = 0
        var defsCalls = 0
        override fun defs(sessionId: Long): Map<Int, HookDef> { defsCalls++; return defsMap }
        override fun threads(sessionId: Long): Map<Int, String> { threadCalls++; return mapOf(1 to "main") }
        override fun scan(sessionId: Long, afterSeq: Long, limit: Int, fetch: Set<Int>, known: Set<Int>): ScanPage {
            afterSeqs += afterSeq
            val page = rows.filter { it.seq > afterSeq }.take(limit)
            examined += page.size
            return ScanPage(page.filter { it.hook.hookId in fetch || it.hook.hookId !in known }, page.lastOrNull()?.seq ?: afterSeq, page.size)
        }
        override fun maxSeq(sessionId: Long) = rows.lastOrNull()?.seq ?: 0L
        override fun tail(sessionId: Long, limit: Int, category: String?, upTo: Long): List<HookRow> {
            tails++
            return rows.filter {
                val c = defsMap[it.hook.hookId]?.category
                it.seq <= upTo && c != null && (if (category != null) c == category else c != "net")
            }.takeLast(limit)
        }
    }

    @Test fun `sin filas net el cursor avanza y no se reescanea`() = runBlocking {
        val src = FakeSource(defs)
        for (i in 1..5000) src.rows += HookRow(i.toLong(), hook(5, 0, 0))
        val feed = NetFeed(src, 1, NetState(reorderNs = 0))
        feed.pollOnce()
        assertEquals(5000, src.examined)
        val firstAfter = src.afterSeqs.size
        for (i in 5001..5010) src.rows += HookRow(i.toLong(), hook(5, 0, 0))
        feed.pollOnce()
        assertEquals(5010, src.examined)                 // solo 10 filas nuevas examinadas
        assertEquals(5000L, src.afterSeqs[firstAfter])   // el segundo sondeo parte del cursor, no de 0
        Unit
    }

    @Test fun `el feed de red entrega ordenado y avanza el cursor aunque falle la decodificacion`() = runBlocking {
        val src = FakeSource(defs)
        src.rows += httpRows(1, 1, "/a")
        src.rows += HookRow(3, hook(3, 0, 2, WireValue.Bytes(byteArrayOf(0x16, 3, 1, 0, 1, 1), false, 6L)))
        val feed = NetFeed(src, 1, NetState(reorderNs = 0))
        feed.pollOnce()
        assertEquals(2, feed.entries.value.size)
        feed.pollOnce()
        assertEquals(3L, src.afterSeqs.last())
        Unit
    }

    @Test fun `eventos carga cola, filtra por categoria recargando solo la cola y cachea hilos`() = runBlocking {
        val src = FakeSource(defs)
        var seq = 0L
        repeat(700) { src.rows += HookRow(++seq, hook(5, 0, 0, WireValue.Str("m$seq", false))) }
        src.rows += HookRow(++seq, hook(11, 0, 0, WireValue.Str("boom", false)))
        src.rows += HookRow(++seq, hook(3, 0, 1, bytes("net")))   // net: nunca en Eventos
        val feed = EventsFeed(src, 1)
        feed.pollOnce()
        assertEquals(500, feed.rows.value.size)
        assertEquals(1, src.tails)
        assertTrue(feed.rows.value.none { feed.defs.value[it.hook.hookId]?.category == "net" })
        feed.category.value = "exception"
        feed.pollOnce()
        assertEquals(2, src.tails)
        assertEquals(listOf("boom"), feed.rows.value.map { (it.hook.values[0] as WireValue.Str).text })
        val calls = src.threadCalls
        src.rows += HookRow(++seq, hook(11, 0, 0, WireValue.Str("otra", false)))
        feed.pollOnce()
        assertEquals(2, feed.rows.value.size)
        assertEquals(calls, src.threadCalls)   // el tid 1 ya se consultó
        Unit
    }

    @Test fun `mezcla de eventos excluye red y respeta tope`() {
        val rows = (1L..10L).map { HookRow(it, hook(if (it % 2 == 0L) 3 else 5, 0, 0)) }
        val m = mergeEventWindow(emptyList(), rows, defs, window = 3)
        assertEquals(listOf(5L, 7L, 9L), m.map { it.seq })
    }

    @Test fun `fila con definicion desconocida se retiene y se reintenta`() = runBlocking {
        val src = FakeSource(emptyMap())
        src.rows += httpRows(1, 1, "/a")
        val feed = NetFeed(src, 1, NetState(reorderNs = 0), clock = ticking())
        feed.pollOnce()
        assertTrue(feed.entries.value.isEmpty())
        src.defsMap = defs
        feed.pollOnce()
        assertEquals(1, feed.entries.value.size)
        Unit
    }

    @Test fun `eventos retienen filas sin definicion y las muestran despues`() = runBlocking {
        val src = FakeSource(mapOf(11 to defs[11]!!))
        val feed = EventsFeed(src, 1, clock = ticking())
        feed.pollOnce()                                   // carga inicial (vacia)
        src.rows += HookRow(1, hook(5, 0, 0, WireValue.Str("hola", false)))
        feed.pollOnce()                                   // el HookDef 5 aun no existe
        assertTrue(feed.rows.value.isEmpty())
        src.defsMap = defs
        feed.pollOnce()
        assertEquals(listOf(1L), feed.rows.value.map { it.seq })
        Unit
    }

    private fun ticking(): () -> Long { var t = 0L; return { t += 5000; t } }

    @Test fun `el refresco de definiciones con filas retenidas se limita a una vez cada 2 s`() = runBlocking {
        var now = 0L
        val src = FakeSource(mapOf(11 to defs[11]!!))
        val feed = EventsFeed(src, 1, clock = { now })
        feed.pollOnce()                                   // carga inicial (vacia)
        src.rows += HookRow(1, hook(5, 0, 0, WireValue.Str("x", false)))
        feed.pollOnce()                                   // fila sin definicion: se retiene
        val first = src.defsCalls
        repeat(5) { feed.pollOnce() }
        assertEquals(first, src.defsCalls)       // dentro de la ventana de 2 s no se vuelve a consultar
        now += 2500
        feed.pollOnce()
        assertEquals(first + 1, src.defsCalls)
        Unit
    }

    @Test fun `sin duplicados entre la cola recargada y las filas retenidas`() = runBlocking {
        val noDef = HookRow(2, hook(5, 0, 0, WireValue.Str("dup", false)))
        val src = FakeSource(mapOf(11 to defs[11]!!))
        src.rows += HookRow(1, hook(11, 0, 0, WireValue.Str("a", false)))
        val feed = EventsFeed(src, 1, clock = ticking())
        feed.pollOnce()
        src.rows += noDef
        feed.pollOnce()                                    // seq 2 retenido: su def (log) aun no existe
        src.defsMap = defs
        feed.category.value = "log"; feed.category.value = null   // fuerza recarga de cola que ya incluye seq 2
        feed.pollOnce()
        assertEquals(1, feed.rows.value.count { it.seq == 2L })
        Unit
    }

    @Test fun `con la sesion terminada cambiar de categoria recarga la cola`() = runBlocking {
        val src = FakeSource(defs)
        src.rows += HookRow(1, hook(5, 0, 0, WireValue.Str("log1", false)))
        src.rows += HookRow(2, hook(11, 0, 0, WireValue.Str("boom", false)))
        val feed = EventsFeed(src, 1)
        val job = kotlinx.coroutines.GlobalScope.launch { feed.run(finished = { true }, pollMs = { 1 }, endedMs = 5) }
        kotlinx.coroutines.withTimeout(5000) { while (feed.rows.value.size != 2) kotlinx.coroutines.delay(5) }
        feed.category.value = "exception"
        kotlinx.coroutines.withTimeout(5000) { while (feed.rows.value.size != 1) kotlinx.coroutines.delay(5) }
        assertEquals(listOf(2L), feed.rows.value.map { it.seq })
        job.cancel()
        Unit
    }

    @Test fun `ganchos no disponibles por pestana y refresco cuando pasan a disponibles`() = runBlocking {
        val off = defs + mapOf(1 to HookDef(1, "net", "(no disponible) tls.write"), 11 to HookDef(11, "exception", "(no disponible) exception.catch"))
        assertEquals(listOf("tls.write"), unavailableHooks(off, net = true))
        assertEquals(listOf("exception.catch"), unavailableHooks(off, net = false))
        assertEquals("1 gancho no disponible en esta versión de Android", unavailableSummary(1))
        assertEquals("3 ganchos no disponibles en esta versión de Android", unavailableSummary(3))
        var now = 0L
        val src = FakeSource(off)
        val net = NetFeed(src, 1, NetState(reorderNs = 0), clock = { now })
        val ev = EventsFeed(src, 1, clock = { now })
        net.pollOnce(); ev.pollOnce()
        assertEquals(listOf("tls.write"), net.unavailable.value)
        src.defsMap = defs                          // setStatus: "(no disponible) X" -> "X"
        now += 2500
        net.pollOnce(); ev.pollOnce()
        assertTrue(net.unavailable.value.isEmpty())
        assertEquals("tls.write", ev.defs.value[1]!!.name)
        assertTrue(unavailableHooks(ev.defs.value, net = false).isEmpty())
        val calls = src.defsCalls
        now += 2500
        net.pollOnce(); ev.pollOnce()
        assertEquals(calls, src.defsCalls)           // sin no disponibles ni retenidas no se vuelve a consultar
        Unit
    }

    @Test fun `desactivados por opcion no cuentan como no disponibles ni se refrescan`() = runBlocking {
        val off = defs + mapOf(11 to HookDef(11, "exception", "(desactivado) exception.catch"))
        assertTrue(unavailableHooks(off, net = false).isEmpty())
        assertEquals(listOf("exception.catch"), disabledHooks(off, net = false))
        assertEquals("1 gancho desactivado por opción", hooksSummary(0, 1))
        assertEquals("2 ganchos no disponibles en esta versión de Android · 1 desactivado por opción", hooksSummary(2, 1))
        assertEquals("1 gancho no disponible en esta versión de Android", hooksSummary(1, 0))
        var now = 0L
        val src = FakeSource(off)
        val net = NetFeed(src, 1, NetState(reorderNs = 0), clock = { now })
        val ev = EventsFeed(src, 1, clock = { now })
        net.pollOnce(); ev.pollOnce()
        val calls = src.defsCalls
        repeat(3) { now += 2500; net.pollOnce(); ev.pollOnce() }
        assertEquals(calls, src.defsCalls)   // nada que cambie en la sesión: sin relectura de hook_defs cada 2 s
        assertTrue(net.unavailable.value.isEmpty() && net.disabled.value.isEmpty())
        Unit
    }

    @Test fun `PendingRows acota y libera en orden`() {
        val p = PendingRows(cap = 3)
        p.hold((1L..5L).map { HookRow(it, hook(if (it % 2 == 0L) 5 else 99, 0, 0)) })
        assertEquals(3, p.size)
        assertEquals(listOf(4L), p.release(mapOf(5 to HookDef(5, "log", "x"))).map { it.seq })
        assertEquals(2, p.size)
    }

    @Test fun `run se detiene tras el ultimo sondeo cuando la sesion termino`() = runBlocking {
        val src = FakeSource(defs)
        src.rows += httpRows(1, 1, "/a")
        val net = NetFeed(src, 1, NetState(reorderNs = 0))
        net.run(finished = { true }, pollMs = { 1 })
        assertEquals(1, net.entries.value.size)
        Unit
    }

    @Test fun `con el reordenado de produccion el ultimo intercambio sale al terminar la sesion`() = runBlocking {
        val src = FakeSource(defs)
        src.rows += httpRows(1, 1, "/a")
        val net = NetFeed(src, 1)   // NetState por defecto = ventana de produccion (50 ms)
        net.run(finished = { true }, pollMs = { 1 })
        assertEquals(1, net.entries.value.size)
        Unit
    }

    @Test fun `flushIdle suelta lo retenido por el reordenado`() {
        val s = NetState()
        s.ingest(httpRows(1, 1, "/a"), defs)
        assertTrue(s.held > 0)
        assertTrue(s.entries.isEmpty())
        assertTrue(s.flushIdle())
        assertEquals(1, s.entries.size)
        assertEquals(0, s.held)
    }

    @Test fun `eventos recortan bytes a 4 KiB y acotan la ventana por bytes`() {
        val big = WireValue.Bytes(ByteArray(10_000), false, 10_000L)
        val r = trimForDisplay(HookRow(1, hook(13, 0, 0, big)))
        val b = r.hook.values[0] as WireValue.Bytes
        assertEquals(4096, b.data.size); assertEquals(10_000L, b.totalLen)
        assertTrue(NetFormat.eventLine(r.hook, defs).contains("bytes[10000]"))
        val rows = (1L..10L).map { HookRow(it, hook(13, 0, 0, WireValue.Bytes(ByteArray(3000), false, 3000L))) }
        val m = mergeEventWindow(emptyList(), rows, defs, maxBytes = 10_000)
        assertTrue(m.size in 2..4)
        assertEquals(10L, m.last().seq)
    }

    // ---------- formato ----------

    @Test fun `una linea por categoria`() {
        fun line(id: Int, vararg v: WireValue) = NetFormat.eventLine(hook(id, 0, 0, *v), defs)
        assertEquals("I/Tag: hola", line(5, WireValue.IntV(4), WireValue.Str("Tag", false), WireValue.Str("hola", false)))
        assertEquals("SQL SELECT 1  args=a, 2", line(6, WireValue.Str("SELECT 1", false), WireValue.Str("a", false), WireValue.IntV(2)))
        assertEquals("put k=v", line(7, WireValue.Str("k", false), WireValue.Str("v", false)))
        assertEquals("thrown java.io.IOException · fallo", line(11, WireValue.Str("java.io.IOException", false), WireValue.Str("fallo", false)))
        assertEquals("startActivity act · cmp", line(12, WireValue.Str("act", false), WireValue.Str("cmp", false)))
        assertTrue(line(13, bytes("abc")).startsWith("Cipher.doFinal bytes[3] 616263"))
        assertEquals("DexClassLoader.<init> /data/x.dex", line(14, WireValue.Str("/data/x.dex", false)))
    }

    @Test fun `detalle de evento y etiquetas en espanol`() {
        val d = NetFormat.eventDetail(HookRow(7, hook(13, 1, 99, bytes("abc"), WireValue.IntV(3))), defs, mapOf(1 to "main"))
        assertTrue(d[0].startsWith("#7 · [Cifrado] Cipher.doFinal"))
        assertTrue(d[1].contains("hilo main (1)") && d[1].contains("retorno") && d[1].contains("objeto #99"))
        assertTrue(d.any { it.startsWith("valor0 = bytes[3]") && it.contains("61 62 63") })
        assertTrue(d.contains("valor1 = 3"))
        assertEquals("Preferencias", categoryLabel("prefs"))
        assertEquals("Carga de código", categoryLabel("dex"))
        assertEquals("Excepciones", categoryLabel("exception"))
        assertEquals("Librerías", categoryLabel("lib"))
        assertEquals("Cifrado", categoryLabel("crypto"))
        assertEquals("raro", categoryLabel("raro"))
    }

    @Test fun `json con sangria y hex`() {
        assertEquals("{\n  \"a\": 1,\n  \"b\": [\n    true,\n    {}\n  ]\n}", NetFormat.prettyJson("""{"a":1,"b":[true,{}]}"""))
        assertNull(NetFormat.prettyJson("{no"))
        assertNull(NetFormat.prettyJson("{a b}"))
        assertNull(NetFormat.prettyJson("{\"a\":}"))
        assertTrue(NetFormat.hex(byteArrayOf(0, 65, 0x7f)).contains("00 41 7f"))
        val body = NetFormat.bodyText(listOf("Content-Type" to "application/json"), """{"x":"a,b"}""".toByteArray())
        assertEquals("{\n  \"x\": \"a,b\"\n}", body)
        assertTrue(NetFormat.bodyText(emptyList(), byteArrayOf(0, 1, 2, -1)).startsWith("(binario"))
    }

    @Test fun `looksText distingue binario con bytes altos y tolera corte final`() {
        assertFalse(NetFormat.looksText(byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0xC3.toByte(), 0x28)))
        assertTrue(NetFormat.looksText("héllo".toByteArray()))
        val cutEnd = ("a".repeat(511) + "é").toByteArray()   // el carácter queda cortado en el byte 512 del muestreo
        assertTrue(NetFormat.looksText(cutEnd))
    }

    @Test fun `cuerpos grandes se acotan`() {
        val big = ByteArray(200_000) { 'a'.code.toByte() }
        val t = NetFormat.bodyText(listOf("Content-Type" to "text/plain"), big)
        assertTrue(t.length < 70_000)
        assertTrue(t.endsWith("(${200_000 - NetFormat.MAX_TEXT} bytes más)"))
    }

    @Test fun `linea de una fila http con candado`() {
        val s = NetState(reorderNs = 0)
        s.ingest(listOf(
            HookRow(1, hook(1, 0, 1, bytes("GET /hello HTTP/1.1\r\nHost: h\r\n\r\n"))),
            HookRow(2, hook(2, 1, 1, bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi"))),
        ), defs)
        val line = NetFormat.entryLine(s.entries.single())
        assertTrue(line.startsWith(NetFormat.LOCK) && line.contains("GET") && line.contains("/hello") && line.contains("200"))
    }
}
