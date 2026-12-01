package com.lordmacu.inspector.net

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionAssemblerTest {
    private val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

    private fun run(chunks: List<NetChunk>, closeId: Long? = null): List<NetItem> {
        val a = ConnectionAssembler()
        val out = ArrayList<NetItem>()
        chunks.forEach { out += a.feed(it) }
        if (closeId != null) out += a.close(closeId)
        return out
    }

    private fun c(out: Boolean, b: ByteArray, ts: Long = 1, id: Long = 1) = NetChunk(id, out, b, ts, true)

    // ---------- HTTP/2 ----------
    private fun h2Exchange(): Pair<ByteArray, ByteArray> {
        val reqHdr = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to "/api/x", ":authority" to "ex.com", "content-type" to "text/plain"))
        // HEADERS (sin END_HEADERS) + CONTINUATION + DATA con END_STREAM
        val client = cat(
            preface,
            h2Frame(4, 0, 0, ByteArray(0)),
            h2Frame(1, 0, 1, reqHdr.copyOfRange(0, 10)),
            h2Frame(9, 4, 1, reqHdr.copyOfRange(10, reqHdr.size)),
            h2Frame(0, 0, 1, "hel".toByteArray()),
            h2Frame(0, 1, 1, "lo".toByteArray()),
        )
        val respHdr = hpackLiterals(listOf(":status" to "200", "content-type" to "text/plain", "content-encoding" to "gzip"))
        val body = gzip("respuesta".toByteArray())
        val server = cat(
            h2Frame(4, 0, 0, ByteArray(0)),
            h2Frame(1, 4, 1, respHdr),
            h2Frame(0, 0, 1, body.copyOfRange(0, 5)),
            h2Frame(0, 1, 1, body.copyOfRange(5, body.size)),
        )
        return client to server
    }

    private fun checkH2(items: List<NetItem>) {
        assertEquals(1, items.size)
        val e = items[0] as HttpExchange
        assertEquals("POST", e.method)
        assertEquals("https://ex.com/api/x", e.url)
        assertEquals(200, e.status)
        assertEquals("hello", String(e.reqBody))
        assertEquals("respuesta", String(e.respBody))
        assertEquals(false, e.truncated)
        assertEquals("h2", e.protocol)
    }

    @Test fun `HTTP2 HEADERS CONTINUATION DATA END_STREAM`() {
        val (cl, sv) = h2Exchange()
        checkH2(run(listOf(c(true, cl), c(false, sv))))
    }

    @Test fun `HTTP2 fragmentado al azar da lo mismo`() {
        val (cl, sv) = h2Exchange()
        for (seed in 1..40) {
            val r = Random(seed.toLong())
            val ch = randomSplit(cl, r, 13).map { c(true, it) }.toMutableList<NetChunk>()
            val sh = randomSplit(sv, r, 13).map { c(false, it) }
            // intercala respetando el orden dentro de cada dirección
            val mixed = ArrayList<NetChunk>()
            var i = 1; var j = 0; mixed += ch[0]
            while (i < ch.size || j < sh.size) {
                if (j >= sh.size || (i < ch.size && r.nextBoolean())) mixed += ch[i++] else mixed += sh[j++]
            }
            // la respuesta nunca antes de la primera petición
            checkH2(run(mixed))
        }
    }

    // ---------- HTTP/1.1 ----------
    private val req1 = "POST /up HTTP/1.1\r\nHost: a.com\r\nContent-Length: 5\r\n\r\nhello".toByteArray()
    private fun resp1(): ByteArray {
        val body = gzip("{\"ok\":true}".toByteArray())
        return cat(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(),
            "${body.size.toString(16)}\r\n".toByteArray(), body, "\r\n0\r\n\r\n".toByteArray(),
        )
    }

    private fun checkH1(items: List<NetItem>) {
        assertEquals(1, items.size)
        val e = items[0] as HttpExchange
        assertEquals("POST", e.method)
        assertEquals("https://a.com/up", e.url)
        assertEquals(200, e.status)
        assertEquals("hello", String(e.reqBody))
        assertEquals("{\"ok\":true}", String(e.respBody))
        assertEquals(false, e.truncated)
    }

    @Test fun `HTTP1 Content-Length y chunked con gzip`() {
        checkH1(run(listOf(c(true, req1), c(false, resp1()))))
    }

    @Test fun `HTTP1 fragmentado al azar da lo mismo`() {
        for (seed in 1..40) {
            val r = Random(seed.toLong())
            val ch = randomSplit(req1, r, 7).map { c(true, it) }
            val sh = randomSplit(resp1(), r, 7).map { c(false, it) }
            checkH1(run(ch + sh))
            val mixed = ArrayList<NetChunk>()
            var i = 1; var j = 0; mixed += ch[0]
            while (i < ch.size || j < sh.size) {
                if (j >= sh.size || (i < ch.size && r.nextBoolean())) mixed += ch[i++] else mixed += sh[j++]
            }
            checkH1(run(mixed))
        }
    }

    @Test fun `HTTP1 keep-alive con dos intercambios`() {
        val r1 = "GET /a HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray()
        val s1 = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray()
        val items = run(listOf(c(true, r1 + r1), c(false, s1 + s1)))
        assertEquals(2, items.size)
        assertEquals(listOf("ok", "ok"), items.map { String((it as HttpExchange).respBody) })
        assertEquals("http://h/a".replace("http", "https"), (items[1] as HttpExchange).url)
    }

    @Test fun `HTTP1 respuesta hasta el cierre`() {
        val items = run(
            listOf(c(true, "GET /s HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray()), c(false, "HTTP/1.1 200 OK\r\n\r\nabc".toByteArray()), c(false, "def".toByteArray())),
            closeId = 1,
        )
        assertEquals("abcdef", String((items.single() as HttpExchange).respBody))
        assertEquals(false, (items.single() as HttpExchange).truncated)
    }

    @Test fun `HTTP1 cuerpo incompleto al cerrar queda truncado`() {
        val items = run(
            listOf(c(true, "GET /s HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray()), c(false, "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc".toByteArray())),
            closeId = 1,
        )
        val e = items.single() as HttpExchange
        assertTrue(e.truncated)
        assertEquals("abc", String(e.respBody))
    }

    // ---------- gRPC ----------
    @Test fun `gRPC decodifica protobuf`() {
        val msg = byteArrayOf(0x08, 0x96.toByte(), 0x01)
        val grpc = byteArrayOf(0, 0, 0, 0, 3) + msg
        val reqHdr = hpackLiterals(listOf(":method" to "POST", ":path" to "/pkg.Svc/Call", ":authority" to "g.com", "content-type" to "application/grpc"))
        val respHdr = hpackLiterals(listOf(":status" to "200", "content-type" to "application/grpc"))
        val cl = cat(preface, h2Frame(1, 4, 1, reqHdr), h2Frame(0, 1, 1, grpc))
        val sv = cat(h2Frame(1, 4, 1, respHdr), h2Frame(0, 0, 1, grpc), h2Frame(1, 5, 1, hpackLiterals(listOf("grpc-status" to "0"))))
        val e = run(listOf(c(true, cl), c(false, sv))).single() as HttpExchange
        assertNotNull(e.respDecoded)
        assertTrue(e.respDecoded!!.contains("1: 150"))
        assertTrue(e.reqDecoded!!.contains("1: 150"))
        assertEquals("0", e.respHeaders.header("grpc-status"))
    }

    // ---------- WebSocket ----------
    private val upgradeReq = "GET /ws HTTP/1.1\r\nHost: w.com\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: x\r\n\r\n".toByteArray()
    private fun upgradeResp(ext: String = "") =
        ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" + ext + "\r\n").toByteArray()

    @Test fun `WebSocket enmascarado y fragmentado`() {
        val mask = byteArrayOf(1, 2, 3, 4)
        val cl = cat(
            upgradeReq,
            wsFrame(1, "hol".toByteArray(), fin = false, mask = mask),
            wsFrame(0, "a mundo".toByteArray(), fin = true, mask = mask),
        )
        val sv = cat(upgradeResp(), wsFrame(2, byteArrayOf(1, 2, 3)), wsFrame(9, "p".toByteArray()))
        val items = run(listOf(c(true, cl), c(false, sv)))
        assertTrue(items[0] is HttpExchange)
        assertEquals(101, (items[0] as HttpExchange).status)
        val ws = items.drop(1).map { it as WsMessage }
        val t = ws.single { it.outgoing }
        assertEquals("hola mundo", t.text)
        val bin = ws.first { !it.outgoing && it.opcode == 2 }
        assertArrayEquals(byteArrayOf(1, 2, 3), bin.bytes)
        assertEquals(9, ws.last().opcode)
    }

    @Test fun `WebSocket fragmentado al azar da lo mismo`() {
        val mask = byteArrayOf(9, 8, 7, 6)
        val cl = cat(upgradeReq, wsFrame(1, "uno".toByteArray(), fin = false, mask = mask), wsFrame(0, "dos".toByteArray(), mask = mask), wsFrame(1, ByteArray(300) { 'x'.code.toByte() }, mask = mask))
        val sv = cat(upgradeResp(), wsFrame(1, "srv".toByteArray()))
        for (seed in 1..30) {
            val r = Random(seed.toLong())
            val chunks = randomSplit(cl, r, 9).map { c(true, it) } + randomSplit(sv, r, 9).map { c(false, it) }
            val ws = run(chunks).filterIsInstance<WsMessage>()
            assertEquals(listOf("unodos", "x".repeat(300)), ws.filter { it.outgoing }.map { it.text })
            assertEquals(listOf("srv"), ws.filter { !it.outgoing }.map { it.text })
        }
    }

    @Test fun `WebSocket permessage-deflate con contexto compartido`() {
        val ext = "Sec-WebSocket-Extensions: permessage-deflate\r\n"
        val d = WsDeflater()
        val m1 = "hola hola hola hola hola".toByteArray()
        val m2 = "hola hola hola hola mundo".toByteArray()
        val sv = cat(upgradeResp(ext), wsFrame(1, d.compress(m1), rsv1 = true), wsFrame(1, d.compress(m2), rsv1 = true))
        val ws = run(listOf(c(true, upgradeReq), c(false, sv))).filterIsInstance<WsMessage>()
        assertEquals(listOf("hola hola hola hola hola", "hola hola hola hola mundo"), ws.map { it.text })
    }

    @Test fun `WebSocket permessage-deflate sin contexto entre mensajes`() {
        val ext = "Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n"
        val d = WsDeflater(reset = true)
        val sv = cat(upgradeResp(ext), wsFrame(1, d.compress("abcabcabc".toByteArray()), rsv1 = true), wsFrame(1, d.compress("abcabcabd".toByteArray()), rsv1 = true))
        val ws = run(listOf(c(true, upgradeReq), c(false, sv))).filterIsInstance<WsMessage>()
        assertEquals(listOf("abcabcabc", "abcabcabd"), ws.map { it.text })
    }

    // ---------- Lado servidor (la app atiende: la petición llega entrante) ----------
    @Test fun `HTTP1 lado servidor se decodifica sin truncar`() {
        checkH1(run(listOf(c(false, req1), c(true, resp1()))))
    }

    @Test fun `HTTP2 lado servidor se decodifica sin truncar`() {
        val (cl, sv) = h2Exchange()
        checkH2(run(listOf(c(false, cl), c(true, sv))))
    }

    @Test fun `HTTP2 lado servidor que manda SETTINGS antes del preface`() {
        val (cl, sv) = h2Exchange()
        val settings = h2Frame(4, 0, 0, ByteArray(0))
        val rest = sv.copyOfRange(settings.size, sv.size)
        checkH2(run(listOf(c(true, settings), c(false, cl), c(true, rest))))
    }

    @Test fun `bytes salientes que no son SETTINGS siguen decidiendo crudo al instante`() {
        val a = ConnectionAssembler()
        assertTrue(a.feed(c(true, byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0))).single() is RawChunk)
    }

    @Test fun `WebSocket lado servidor conserva la direccion real`() {
        val mask = byteArrayOf(1, 2, 3, 4)
        val cl = cat(upgradeReq, wsFrame(1, "cli".toByteArray(), mask = mask))
        val sv = cat(upgradeResp(), wsFrame(1, "srv".toByteArray()))
        val items = run(listOf(c(false, cl), c(true, sv)))
        assertEquals(101, (items[0] as HttpExchange).status)
        val ws = items.filterIsInstance<WsMessage>()
        assertEquals("cli", ws.single { !it.outgoing }.text)
        assertEquals("srv", ws.single { it.outgoing }.text)
    }

    // ---------- Crudo ----------
    @Test fun `bytes desconocidos salen como RawChunk`() {
        val items = run(listOf(c(true, byteArrayOf(1, 2, 3)), c(false, byteArrayOf(4))))
        assertEquals(2, items.size)
        assertTrue(items.all { it is RawChunk })
    }

    @Test fun `prefijo ambiguo espera mas bytes antes de decidir`() {
        val a = ConnectionAssembler()
        assertTrue(a.feed(c(true, "GE".toByteArray())).isEmpty())
        assertTrue(a.feed(c(true, "T /x HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray())).isEmpty())
        val out = a.feed(c(false, "HTTP/1.1 204 No Content\r\n\r\n".toByteArray()))
        assertEquals(204, (out.single() as HttpExchange).status)
    }

    @Test fun `conexiones independientes por connId`() {
        val a = ConnectionAssembler()
        a.feed(c(true, "GET /1 HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray(), id = 1))
        a.feed(c(true, "GET /2 HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray(), id = 2))
        val o2 = a.feed(c(false, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(), id = 2))
        assertEquals("https://h/2", (o2.single() as HttpExchange).url)
    }
}
