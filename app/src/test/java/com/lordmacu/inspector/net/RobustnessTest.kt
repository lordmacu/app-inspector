package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.Deflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

private fun chunk(out: Boolean, b: ByteArray, id: Long = 1, ts: Long = 1, truncated: Boolean = false) =
    NetChunk(id, out, b, ts, true, truncated)

private fun runAll(chunks: List<NetChunk>, close: Boolean = true): List<NetItem> {
    val a = ConnectionAssembler()
    val out = ArrayList<NetItem>()
    chunks.forEach { out += a.feed(it) }
    if (close) chunks.map { it.connId }.distinct().forEach { out += a.close(it) }
    return out
}

private fun s(b: ByteArray) = String(b, Charsets.ISO_8859_1)

class RobustnessTest {
    // ---------------- HPACK ----------------
    @Test fun `HPACK entero desbordado lanza HpackException controlada`() {
        val bad = hex("7f 80 80 80 80 08")
        try { HpackDecoder().decode(bad); assertTrue(false) } catch (_: HpackException) { }
        try { HpackDecoder().decode(hex("00 7f 80 80 80 80 08")); assertTrue(false) } catch (_: HpackException) { }
    }

    @Test fun `HPACK size update vacia la tabla y el indice deja de existir`() {
        val d = HpackDecoder()
        val o = ByteArrayOutputStream()
        HpackEnc.literalIncr(o, "x-a", "xyz", false)
        assertEquals(listOf("x-a" to "xyz"), d.decode(o.toByteArray()))
        assertEquals(listOf("x-a" to "xyz"), d.decode(hex("be")))
        d.decode(hex("3f e1 1f")) // size update a 4096: conserva
        assertEquals(listOf("x-a" to "xyz"), d.decode(hex("be")))
        d.decode(hex("20")) // size update a 0: vacía
        try { d.decode(hex("be")); assertTrue(false) } catch (_: HpackException) { }
    }

    @Test fun `HPACK tamano en octetos crudos aun con bytes no UTF8`() {
        // valor Latin-1 0xE9 (1 octeto; como U+FFFD serían 3): con tabla de 40 octetos cabe y se referencia
        val d = HpackDecoder(35)
        val o = ByteArrayOutputStream()
        o.write(0x40); o.write(1); o.write('n'.code); o.write(1); o.write(0xE9) // 1+1+32 = 34 <= 40
        d.decode(o.toByteArray())
        assertEquals(1, d.decode(hex("be")).size)
    }

    // ---------------- HTTP/2 ----------------
    private fun reqBlock(path: String, idxName: Boolean = true, huff: Boolean = true, extra: (ByteArrayOutputStream) -> Unit = {}): ByteArray {
        val o = ByteArrayOutputStream()
        HpackEnc.indexed(o, 2) // :method GET
        HpackEnc.indexed(o, 7) // :scheme https
        HpackEnc.literalIncrIdx(o, 4, path, huff) // :path
        HpackEnc.literalIncrIdx(o, 1, "ex.com", huff) // :authority
        extra(o)
        return o.toByteArray()
    }

    @Test fun `HTTP2 tabla dinamica y Huffman entre streams`() {
        val o1 = reqBlock("/uno") { HpackEnc.literalIncr(it, "x-token", "abc123", true) }
        // dinámica tras el 1.º: x-token=62, :authority=63, :path=64. El 2.º inserta :path (62) y desplaza.
        val o2 = ByteArrayOutputStream()
        HpackEnc.indexed(o2, 2); HpackEnc.indexed(o2, 7)
        HpackEnc.literalIncrIdx(o2, 4, "/dos", true)
        HpackEnc.indexed(o2, 64) // :authority
        HpackEnc.indexed(o2, 63) // x-token
        val client = cat(PREFACE, h2Frame(1, 5, 1, o1), h2Frame(1, 5, 3, o2.toByteArray()))
        val ra = ByteArrayOutputStream()
        HpackEnc.indexed(ra, 8)
        HpackEnc.literalIncrIdx(ra, 31, "text/plain", true) // content-type -> dinámica 62
        val rb = ByteArrayOutputStream()
        HpackEnc.indexed(rb, 8); HpackEnc.indexed(rb, 62)
        val server = cat(
            h2Frame(1, 4, 1, ra.toByteArray()), h2Frame(0, 1, 1, "a".toByteArray()),
            h2Frame(1, 4, 3, rb.toByteArray()), h2Frame(0, 1, 3, "b".toByteArray()),
        )
        val items = runAll(listOf(chunk(true, client), chunk(false, server))).filterIsInstance<HttpExchange>()
        assertEquals(2, items.size)
        val e1 = items.first { it.url.endsWith("/uno") }
        assertEquals("abc123", e1.reqHeaders.header("x-token"))
        assertEquals("text/plain", e1.respHeaders.header("content-type"))
        assertEquals("a", s(e1.respBody))
        val e2 = items.first { it.url.endsWith("/dos") }
        assertEquals("abc123", e2.reqHeaders.header("x-token"))
        assertEquals("ex.com", e2.reqHeaders.header(":authority"))
        assertEquals("text/plain", e2.respHeaders.header("content-type"))
    }

    @Test fun `HTTP2 relleno y prioridad en HEADERS y DATA`() {
        val block = hpackLiterals(listOf(":method" to "POST", ":path" to "/p", ":authority" to "h"))
        val pad = 3
        val hp = byteArrayOf(pad.toByte()) + byteArrayOf(0, 0, 0, 0, 16) + block + ByteArray(pad)
        val dp = byteArrayOf(2) + "xy".toByteArray() + ByteArray(2)
        val client = cat(PREFACE, h2Frame(1, 0x4 or 0x8 or 0x20, 1, hp), h2Frame(0, 0x8 or 0x1, 1, dp))
        val server = cat(h2Frame(1, 5, 1, hpackLiterals(listOf(":status" to "204"))))
        val e = runAll(listOf(chunk(true, client), chunk(false, server))).filterIsInstance<HttpExchange>().single()
        assertEquals("POST", e.method)
        assertEquals("xy", s(e.reqBody))
        assertEquals(204, e.status)
        assertFalse(e.truncated)
    }

    @Test fun `HTTP2 streams concurrentes con respuestas en otro orden`() {
        val client = cat(
            PREFACE,
            h2Frame(1, 5, 1, hpackLiterals(listOf(":method" to "GET", ":path" to "/a", ":authority" to "h"))),
            h2Frame(1, 5, 3, hpackLiterals(listOf(":method" to "GET", ":path" to "/b", ":authority" to "h"))),
        )
        val server = cat(
            h2Frame(1, 4, 3, hpackLiterals(listOf(":status" to "200"))), h2Frame(0, 0, 3, "B1".toByteArray()),
            h2Frame(1, 4, 1, hpackLiterals(listOf(":status" to "404"))), h2Frame(0, 1, 1, "A".toByteArray()),
            h2Frame(0, 1, 3, "B2".toByteArray()),
        )
        val items = runAll(listOf(chunk(true, client), chunk(false, server))).filterIsInstance<HttpExchange>()
        assertEquals(listOf("a", "b"), items.map { it.url.substringAfterLast('/') })
        assertEquals("A", s(items[0].respBody))
        assertEquals("B1B2", s(items[1].respBody))
    }

    @Test fun `HTTP2 DATA tras RST_STREAM no resucita el stream`() {
        val client = cat(PREFACE, h2Frame(1, 4, 1, hpackLiterals(listOf(":method" to "GET", ":path" to "/a", ":authority" to "h"))))
        val server = cat(h2Frame(3, 0, 1, byteArrayOf(0, 0, 0, 8)), h2Frame(0, 1, 1, "x".toByteArray()))
        val a = ConnectionAssembler()
        val out = a.feed(chunk(true, client)) + a.feed(chunk(false, server))
        assertEquals(1, out.filterIsInstance<HttpExchange>().size)
        assertTrue((out.filterIsInstance<HttpExchange>()[0]).truncated)
        assertTrue(a.close(1).isEmpty())
    }

    @Test fun `HTTP2 roto emite abiertos truncados y el resto como crudo`() {
        val client = cat(PREFACE, h2Frame(1, 4, 1, hpackLiterals(listOf(":method" to "GET", ":path" to "/a", ":authority" to "h"))))
        val bad = h2Frame(1, 4, 3, hex("be")) // índice dinámico inexistente
        val a = ConnectionAssembler()
        a.feed(chunk(true, client))
        val out = a.feed(chunk(true, bad)) + a.feed(chunk(true, byteArrayOf(1, 2, 3)))
        assertTrue(out.any { it is HttpExchange && it.truncated })
        assertTrue(out.any { it is RawChunk && it.bytes.contentEquals(byteArrayOf(1, 2, 3)) })
    }

    @Test fun `HTTP2 chunk truncado por el agente rompe a crudo`() {
        val client = cat(PREFACE, h2Frame(1, 4, 1, hpackLiterals(listOf(":method" to "GET", ":path" to "/a", ":authority" to "h"))))
        val a = ConnectionAssembler()
        val o1 = a.feed(chunk(true, client, truncated = true))
        val o2 = a.feed(chunk(true, byteArrayOf(9, 9)))
        assertTrue((o1 + o2).any { it is HttpExchange && it.truncated })
        assertTrue(o2.single() is RawChunk)
    }

    @Test fun `HTTP2 frame gigante pasa a crudo`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, PREFACE))
        val out = a.feed(chunk(true, byteArrayOf(0x7f, -1, -1, 0, 0, 0, 0, 0, 1) + ByteArray(10)))
        assertTrue(out.any { it is RawChunk })
        assertTrue(a.feed(chunk(true, byteArrayOf(5))).single() is RawChunk)
    }

    // ---------------- HTTP/1 ----------------
    private fun h1(req: String, resp: ByteArray): List<NetItem> =
        runAll(listOf(chunk(true, req.toByteArray()), chunk(false, resp)))

    @Test fun `HTTP1 HEAD y 304 no esperan cuerpo`() {
        val reqs = "HEAD /h HTTP/1.1\r\nHost: a\r\n\r\nGET /g HTTP/1.1\r\nHost: a\r\nIf-None-Match: x\r\n\r\nGET /z HTTP/1.1\r\nHost: a\r\n\r\n"
        val resps = "HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\nHTTP/1.1 304 Not Modified\r\nContent-Length: 9\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
        val items = h1(reqs, resps.toByteArray()).filterIsInstance<HttpExchange>()
        assertEquals(listOf(200, 304, 200), items.map { it.status })
        assertEquals(0, items[0].respBody.size)
        assertEquals(0, items[1].respBody.size)
        assertEquals("ok", s(items[2].respBody))
        assertTrue(items.none { it.truncated })
    }

    @Test fun `HTTP1 pipelining y keep-alive con cuerpos`() {
        val reqs = "POST /1 HTTP/1.1\r\nHost: a\r\nContent-Length: 3\r\n\r\nabcPOST /2 HTTP/1.1\r\nHost: a\r\nContent-Length: 2\r\n\r\nde"
        val resps = "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nXHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nYZ"
        val items = h1(reqs, resps.toByteArray()).filterIsInstance<HttpExchange>()
        assertEquals(listOf("abc", "de"), items.map { s(it.reqBody) })
        assertEquals(listOf("X", "YZ"), items.map { s(it.respBody) })
    }

    @Test fun `HTTP1 chunked con trailers y extensiones, fragmentado al azar`() {
        val resp = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3;ext=1\r\nabc\r\n2\r\nde\r\n0\r\nX-Sum: 7\r\n\r\n".toByteArray()
        for (seed in 1..30) {
            val r = Random(seed.toLong())
            val ch = listOf(chunk(true, "GET /t HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray())) + randomSplit(resp, r, 5).map { chunk(false, it) }
            val e = runAll(ch).filterIsInstance<HttpExchange>().single()
            assertEquals("abcde", s(e.respBody))
            assertEquals("7", e.respHeaders.header("x-sum"))
        }
    }

    @Test fun `HTTP1 hasta el cierre fragmentado al azar`() {
        val resp = "HTTP/1.1 200 OK\r\n\r\nel cuerpo sin longitud".toByteArray()
        for (seed in 1..20) {
            val r = Random(seed.toLong())
            val ch = listOf(chunk(true, "GET /t HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray())) + randomSplit(resp, r, 4).map { chunk(false, it) }
            val e = runAll(ch).filterIsInstance<HttpExchange>().single()
            assertEquals("el cuerpo sin longitud", s(e.respBody))
            assertFalse(e.truncated)
        }
    }

    @Test fun `HTTP1 CRLF inicial en el mismo chunk no vacia la linea de inicio`() {
        val e = runAll(listOf(chunk(true, "\r\nGET /c HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()), chunk(false, "HTTP/1.1 204 x\r\n\r\n".toByteArray())))
            .filterIsInstance<HttpExchange>().single()
        assertEquals("GET", e.method)
        assertEquals("https://a/c", e.url)
    }

    @Test fun `HTTP1 respuesta temprana no desfasa los emparejamientos`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "POST /up HTTP/1.1\r\nHost: a\r\nContent-Length: 10\r\n\r\nabc".toByteArray()))
        val early = a.feed(chunk(false, "HTTP/1.1 413 Too Large\r\nContent-Length: 0\r\n\r\n".toByteArray()))
        val e = early.single() as HttpExchange
        assertEquals("POST", e.method)
        assertEquals(413, e.status)
    }

    @Test fun `HTTP1 Content-Length negativo o basura va a crudo sin excepcion`() {
        for (bad in listOf("-1", "abc", "99999999999999999999")) {
            val out = h1("POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: $bad\r\n\r\nzz", ByteArray(0))
            assertTrue(out.any { it is RawChunk || it is HttpExchange })
        }
        val resp = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\nabc".toByteArray()
        val out = h1("GET / HTTP/1.1\r\nHost: a\r\n\r\n", resp)
        assertTrue(out.any { it is RawChunk })
        assertTrue(out.any { it is HttpExchange && it.truncated })
    }

    @Test fun `HTTP1 chunk con CRLF corrupto o tamano no hex pasa a crudo`() {
        val resp = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcXX0\r\n\r\n".toByteArray()
        val out = h1("GET / HTTP/1.1\r\nHost: a\r\n\r\n", resp)
        val e = out.filterIsInstance<HttpExchange>().single()
        assertTrue(e.truncated)
        assertTrue(out.any { it is RawChunk })
    }

    @Test fun `HTTP1 cabecera gigante sin terminar pasa a crudo y no crece`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET / HTTP/1.1\r\nX: ".toByteArray()))
        var raw = false
        repeat(40) {
            val o = a.feed(chunk(true, ByteArray(4096) { 'a'.code.toByte() }))
            if (o.any { it is RawChunk }) raw = true
        }
        assertTrue(raw)
    }

    @Test fun `HTTP1 chunk truncado por el agente marca truncado y pasa a crudo`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET /big HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val o1 = a.feed(chunk(false, "HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\nabc".toByteArray(), truncated = true))
        val e = o1.filterIsInstance<HttpExchange>().single()
        assertTrue(e.truncated)
        assertEquals("abc", s(e.respBody))
        assertTrue(a.feed(chunk(true, "GET /next HTTP/1.1\r\n\r\n".toByteArray())).single() is RawChunk)
    }

    @Test fun `HTTP1 origLen mayor que los bytes cuenta como truncado`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET /big HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val c = NetChunk(1, false, "HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\nabc".toByteArray(), 1, true, origLen = 1000)
        assertTrue(a.feed(c).filterIsInstance<HttpExchange>().single().truncated)
    }

    @Test fun `HTTP1 subida recortada con Content-Length resincroniza el keep-alive`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "POST /bigup HTTP/1.1\r\nHost: a\r\nContent-Length: 1000\r\n\r\n".toByteArray()))
        // el agente recortó la escritura del cuerpo: llegan 64 de 1000 bytes
        assertTrue(a.feed(NetChunk(1, true, ByteArray(64) { 'x'.code.toByte() }, 1, true, truncated = true, origLen = 1000)).isEmpty())
        val o1 = a.feed(chunk(false, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray()))
        val e = o1.filterIsInstance<HttpExchange>().single()
        assertEquals(200, e.status)
        assertTrue(e.truncated)
        assertEquals(64, e.reqBody.size)
        a.feed(chunk(true, "GET /next HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val e2 = a.feed(chunk(false, "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nyes".toByteArray())).single() as HttpExchange
        assertEquals("https://a/next", e2.url)
        assertFalse(e2.truncated)
        assertEquals("yes", s(e2.respBody))
    }

    @Test fun `HTTP1 respuesta recortada con Content-Length sale truncada y la siguiente se decodifica`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET /big HTTP/1.1\r\nHost: a\r\n\r\nGET /b HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val head = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n".toByteArray()
        // recorte justo al final del cuerpo: el mensaje se cierra al saltar el hueco
        val o = a.feed(NetChunk(1, false, head + ByteArray(10), 1, true, truncated = true, origLen = head.size + 100))
        assertTrue((o.single() as HttpExchange).truncated)
        val o2 = a.feed(chunk(false, "HTTP/1.1 204 No Content\r\n\r\n".toByteArray()))
        assertEquals(204, (o2.single() as HttpExchange).status)
    }

    @Test fun `HTTP1 recorte en chunked sigue pasando a crudo`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET /c HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val b = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n10\r\nabc".toByteArray()
        assertTrue(a.feed(NetChunk(1, false, b, 1, true, truncated = true, origLen = b.size + 50)).filterIsInstance<HttpExchange>().single().truncated)
        assertTrue(a.feed(chunk(true, "GET /next HTTP/1.1\r\n\r\n".toByteArray())).single() is RawChunk)
    }

    @Test fun `HTTP1 CONNECT 2xx y 101 sin websocket pasan a crudo`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "CONNECT h:443 HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray()))
        val o = a.feed(chunk(false, "HTTP/1.1 200 Connection established\r\n\r\n\u0016\u0003\u0001".toByteArray(Charsets.ISO_8859_1)))
        assertEquals(200, o.filterIsInstance<HttpExchange>().single().status)
        assertTrue(o.any { it is RawChunk })
        assertTrue(a.feed(chunk(true, byteArrayOf(1, 2))).single() is RawChunk)
    }

    @Test fun `cuerpo mayor que el tope sale truncado pero el framing sigue`() {
        val total = NetLimits.MAX_BODY + 1000
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET /big HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val head = "HTTP/1.1 200 OK\r\nContent-Length: $total\r\n\r\n".toByteArray()
        var out = a.feed(chunk(false, head))
        val blk = ByteArray(1 shl 20)
        var sent = 0
        while (sent < total) { val n = minOf(blk.size, total - sent); out = out + a.feed(chunk(false, blk.copyOf(n))); sent += n }
        val e = out.filterIsInstance<HttpExchange>().single()
        assertTrue(e.truncated)
        assertEquals(NetLimits.MAX_BODY, e.respBody.size)
        // la siguiente respuesta se parsea bien
        a.feed(chunk(true, "GET /n HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val n = a.feed(chunk(false, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nq".toByteArray())).single() as HttpExchange
        assertEquals("q", s(n.respBody))
    }

    @Test fun `bomba gzip se corta en el tope`() {
        val big = ByteArray(NetLimits.MAX_BODY + 4096)
        val gz = gzip(big)
        val head = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${gz.size}\r\n\r\n".toByteArray()
        val e = h1("GET / HTTP/1.1\r\nHost: a\r\n\r\n", head + gz).filterIsInstance<HttpExchange>().single()
        assertTrue(e.truncated)
        assertEquals(NetLimits.MAX_BODY, e.respBody.size)
    }

    // ---------------- WebSocket ----------------
    private val upReq = "GET /ws HTTP/1.1\r\nHost: w\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: k\r\n\r\n".toByteArray()
    private fun upResp(ext: String = "") = ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n$ext\r\n").toByteArray()

    @Test fun `WebSocket ping intercalado dentro de un mensaje fragmentado`() {
        val sv = cat(
            upResp(),
            wsFrame(1, "ho".toByteArray(), fin = false),
            wsFrame(9, "png".toByteArray()),
            wsFrame(0, "la".toByteArray(), fin = true),
        )
        val ws = runAll(listOf(chunk(true, upReq), chunk(false, sv))).filterIsInstance<WsMessage>()
        assertEquals(listOf(9, 1), ws.map { it.opcode })
        assertEquals("hola", ws[1].text)
    }

    @Test fun `WebSocket permessage-deflate fragmentado al azar con contexto compartido`() {
        val d = WsDeflater()
        val msgs = listOf("hola hola hola hola", "hola hola hola mundo", "otra cosa hola hola")
        val sv = cat(upResp("Sec-WebSocket-Extensions: permessage-deflate\r\n"), *msgs.map { wsFrame(1, d.compress(it.toByteArray()), rsv1 = true) }.toTypedArray())
        for (seed in 1..40) {
            val r = Random(seed.toLong())
            val ch = listOf(chunk(true, upReq)) + randomSplit(sv, r, 6).map { chunk(false, it) }
            assertEquals(msgs, runAll(ch).filterIsInstance<WsMessage>().map { it.text })
        }
    }

    @Test fun `WebSocket no_context_takeover reinicia, un flujo con contexto compartido ya no decodifica igual`() {
        val d = WsDeflater() // el emisor SÍ comparte contexto (incumple lo negociado)
        val m1 = "hola hola hola hola hola hola"
        val m2 = "hola hola hola hola hola mundo"
        val sv = cat(
            upResp("Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n"),
            wsFrame(1, d.compress(m1.toByteArray()), rsv1 = true),
            wsFrame(1, d.compress(m2.toByteArray()), rsv1 = true),
        )
        val ws = runAll(listOf(chunk(true, upReq), chunk(false, sv))).filterIsInstance<WsMessage>()
        assertEquals(m1, ws[0].text)
        assertNotEquals(m2, ws[1].text) // con reinicio, las referencias al mensaje previo no resuelven
    }

    @Test fun `WebSocket mensaje con bloque BFINAL no deja vacios a los siguientes`() {
        fun finalMsg(t: String): ByteArray {
            val df = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            df.setInput(t.toByteArray()); df.finish()
            val o = ByteArrayOutputStream(); val tmp = ByteArray(1024)
            while (!df.finished()) { val n = df.deflate(tmp); o.write(tmp, 0, n) }
            return o.toByteArray()
        }
        val sv = cat(upResp("Sec-WebSocket-Extensions: permessage-deflate\r\n"), wsFrame(1, finalMsg("uno"), rsv1 = true), wsFrame(1, finalMsg("dos"), rsv1 = true))
        val ws = runAll(listOf(chunk(true, upReq), chunk(false, sv))).filterIsInstance<WsMessage>()
        assertEquals(listOf("uno", "dos"), ws.map { it.text })
    }

    @Test fun `WebSocket longitud absurda pasa a crudo`() {
        val bad = byteArrayOf(0x81.toByte(), 127, 0x7f, -1, -1, -1, -1, -1, -1, -1)
        val out = runAll(listOf(chunk(true, upReq), chunk(false, upResp() + bad)))
        assertTrue(out.any { it is RawChunk })
    }

    @Test fun `WebSocket chunk truncado rompe a crudo`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, upReq))
        a.feed(chunk(false, upResp()))
        val o = a.feed(chunk(false, wsFrame(1, "hola".toByteArray()), truncated = true))
        assertEquals("hola", (o.filterIsInstance<WsMessage>().single()).text)
        assertTrue(a.feed(chunk(false, byteArrayOf(1))).single() is RawChunk)
    }

    // ---------------- Fuzz ----------------
    private fun fixtures(): List<List<NetChunk>> {
        val reqH = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to "/x", ":authority" to "e.com", "content-type" to "application/grpc"))
        val h2c = cat(PREFACE, h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 4, 1, reqH), h2Frame(0, 1, 1, byteArrayOf(0, 0, 0, 0, 3, 8, -106, 1)))
        val h2s = cat(h2Frame(1, 4, 1, hpackLiterals(listOf(":status" to "200"))), h2Frame(0, 1, 1, "zz".toByteArray()))
        val body = gzip("{\"a\":1}".toByteArray())
        val h1c = "POST /u HTTP/1.1\r\nHost: a\r\nContent-Length: 4\r\n\r\nabcd".toByteArray()
        val h1s = cat("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n${body.size.toString(16)}\r\n".toByteArray(), body, "\r\n0\r\n\r\n".toByteArray())
        val d = WsDeflater()
        val wsc = cat(upReq, wsFrame(1, "hi".toByteArray(), mask = byteArrayOf(1, 2, 3, 4)))
        val wss = cat(upResp("Sec-WebSocket-Extensions: permessage-deflate\r\n"), wsFrame(1, d.compress("hello hello".toByteArray()), rsv1 = true), wsFrame(9, ByteArray(0)))
        return listOf(
            listOf(chunk(true, h2c), chunk(false, h2s)),
            listOf(chunk(true, h1c), chunk(false, h1s)),
            listOf(chunk(true, wsc), chunk(false, wss)),
        )
    }

    private fun feedAll(parts: List<NetChunk>) {
        val a = ConnectionAssembler()
        for (c in parts) a.feed(c)
        a.close(1)
        a.close(1)
    }

    @Test(timeout = 120_000) fun `fuzz no lanza nunca con prefijos, mutaciones y basura`() {
        val fx = fixtures()
        for (seed in 1..400) {
            val r = Random(seed.toLong())
            val f = fx[r.nextInt(fx.size)]
            val parts = ArrayList<NetChunk>()
            for (c in f) {
                var b = c.bytes
                when (r.nextInt(4)) {
                    0 -> b = b.copyOf(r.nextInt(b.size + 1)) // prefijo truncado
                    1 -> { b = b.copyOf(); repeat(1 + r.nextInt(4)) { if (b.isNotEmpty()) b[r.nextInt(b.size)] = r.nextInt(256).toByte() } }
                    2 -> {}
                    else -> b = ByteArray(r.nextInt(300)).also { r.nextBytes(it) }
                }
                for (p in randomSplit(b, r, 1 + r.nextInt(40))) parts += NetChunk(1, c.outgoing, p, 1, true, truncated = r.nextInt(25) == 0)
            }
            feedAll(parts)
        }
        // basura pura detrás de cabeceras válidas de cada protocolo
        val starts = listOf(PREFACE, "GET / HTTP/1.1\r\n".toByteArray(), "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
        for (seed in 1..300) {
            val r = Random(seed.toLong())
            val junk = ByteArray(r.nextInt(2000)).also { r.nextBytes(it) }
            val b = cat(starts[r.nextInt(starts.size)], junk)
            feedAll(randomSplit(b, r, 50).map { NetChunk(1, r.nextBoolean(), it, 1, true) })
        }
    }

    @Test fun `bytes crudos siguen emitiendose tras degradar`() {
        val a = ConnectionAssembler()
        a.feed(chunk(true, "GET / HTTP/1.1\r\nContent-Length: -5\r\n\r\n".toByteArray()))
        val o = a.feed(chunk(true, byteArrayOf(1, 2)))
        assertArrayEquals(byteArrayOf(1, 2), (o.single() as RawChunk).bytes)
    }
}
