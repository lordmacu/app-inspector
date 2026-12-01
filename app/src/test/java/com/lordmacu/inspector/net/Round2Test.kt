package com.lordmacu.inspector.net

import java.util.Random
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val PRE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

private fun ch(out: Boolean, b: ByteArray, truncated: Boolean = false) = NetChunk(1, out, b, 1, true, truncated)
private fun str(b: ByteArray) = String(b, Charsets.ISO_8859_1)

class Round2Test {
    private val uploadHead = "POST /up HTTP/1.1\r\nHost: a\r\nContent-Length: 100000\r\n\r\n"

    @Test fun `subida truncada por el agente conserva el cuerpo parcial de la peticion`() {
        val a = ConnectionAssembler()
        val out = a.feed(ch(true, (uploadHead + "abcdef").toByteArray(), truncated = true)) + a.close(1)
        val e = out.filterIsInstance<HttpExchange>().single()
        assertEquals("POST", e.method)
        assertEquals("abcdef", str(e.reqBody))
        assertTrue(e.truncated)
    }

    @Test fun `cerrar a mitad de subida conserva el cuerpo parcial`() {
        val a = ConnectionAssembler()
        a.feed(ch(true, (uploadHead + "abc").toByteArray()))
        a.feed(ch(true, "def".toByteArray()))
        val e = a.close(1).filterIsInstance<HttpExchange>().single()
        assertEquals("abcdef", str(e.reqBody))
        assertTrue(e.truncated)
    }

    @Test fun `respuesta temprana lleva el cuerpo parcial de la peticion`() {
        val a = ConnectionAssembler()
        a.feed(ch(true, (uploadHead + "abc").toByteArray()))
        val e = a.feed(ch(false, "HTTP/1.1 413 X\r\nContent-Length: 0\r\n\r\n".toByteArray())).single() as HttpExchange
        assertEquals("abc", str(e.reqBody))
        assertTrue(e.truncated)
    }

    @Test fun `HTTP2 el frame que rompe HPACK sale como crudo`() {
        val client = cat(PRE, h2Frame(1, 4, 1, hpackLiterals(listOf(":method" to "GET", ":path" to "/a", ":authority" to "h"))))
        val bad = h2Frame(1, 4, 3, hex("be"))
        val a = ConnectionAssembler()
        a.feed(ch(true, client))
        val out = a.feed(ch(true, bad))
        val raw = out.filterIsInstance<RawChunk>().map { it.bytes.toList() }
        assertTrue(raw.any { it == bad.toList() })
    }

    @Test fun `HTTP2 CONTINUATION por encima del tope sale como crudo`() {
        val a = ConnectionAssembler()
        a.feed(ch(true, PRE))
        a.feed(ch(true, h2Frame(1, 0, 1, ByteArray(10) { 0x40 })))
        var raw = 0
        repeat(12) {
            val o = a.feed(ch(true, h2Frame(9, 0, 1, ByteArray(1 shl 20))))
            raw += o.filterIsInstance<RawChunk>().sumOf { it.bytes.size }
        }
        assertTrue(raw > 0)
    }

    @Test fun `WebSocket mensaje fragmentado a medias sale como crudo al cerrar`() {
        val up = "GET /ws HTTP/1.1\r\nHost: w\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray()
        val resp = "HTTP/1.1 101 S\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray()
        val a = ConnectionAssembler()
        a.feed(ch(true, up))
        a.feed(ch(false, cat(resp, wsFrame(1, "ho".toByteArray(), fin = false), wsFrame(0, "la".toByteArray(), fin = false))))
        val raw = a.close(1).filterIsInstance<RawChunk>().single()
        assertEquals("hola", str(raw.bytes))
    }

    @Test fun `gRPC con muchos mensajes gzip respeta presupuesto total y hex acotado`() {
        fun gz(n: Int): ByteArray {
            val o = java.io.ByteArrayOutputStream()
            GZIPOutputStream(o).use { it.write(ByteArray(n)) }
            return o.toByteArray()
        }
        val one = gz(1 shl 20)
        val msg = byteArrayOf(1, (one.size ushr 24).toByte(), (one.size ushr 16).toByte(), (one.size ushr 8).toByte(), one.size.toByte()) + one
        var body = ByteArray(0)
        repeat(30) { body += msg }
        val text = ProtobufRaw.renderGrpc(body, gzip = true)!!
        assertTrue(text.length < (2 shl 20))
        val msgs = ProtobufRaw.grpcMessages(body, true)
        assertTrue(msgs.sumOf { it.size.toLong() } <= NetLimits.MAX_BODY + (30L * one.size))
    }

    @Test fun `trailers H1 acotados`() {
        val sb = StringBuilder("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\na\r\n0\r\n")
        repeat(150) { sb.append("T$it: v\r\n") }
        sb.append("\r\n")
        val a = ConnectionAssembler()
        a.feed(ch(true, "GET / HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val out = a.feed(ch(false, sb.toString().toByteArray())) + a.close(1)
        assertTrue(out.any { it is HttpExchange && it.truncated })
    }

    @Test fun `cola de peticiones sin respuesta acotada`() {
        val a = ConnectionAssembler()
        var flushed = false
        repeat(400) {
            val o = a.feed(ch(true, "GET /$it HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
            if (o.any { it is HttpExchange }) flushed = true
        }
        assertTrue(flushed)
    }

    @Test fun `fuzz directo de HPACK y Huffman con bytes aleatorios`() {
        for (seed in 1..3000) {
            val r = Random(seed.toLong())
            val b = ByteArray(r.nextInt(80)).also { r.nextBytes(it) }
            try { Huffman.decode(b) } catch (_: HpackException) { }
            val d = HpackDecoder(if (seed % 2 == 0) 256 else 4096)
            repeat(3) { try { d.decode(ByteArray(r.nextInt(60)).also { x -> r.nextBytes(x) }) } catch (_: HpackException) { } }
        }
    }

    @Test fun `fuzz directo de los decodificadores sin pasar por el ensamblador`() {
        for (seed in 1..500) {
            val r = Random(seed.toLong())
            val decs: List<ConnDecoder> = listOf(Http1Parser(1, true), Http2Decoder(1, true))
            for (d in decs) {
                val prefix = if (d is Http2Decoder) PRE else "GET / HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray()
                var data = cat(prefix, ByteArray(r.nextInt(600)).also { r.nextBytes(it) })
                for (p in randomSplit(data, r, 30)) d.feed(r.nextBoolean(), p, 1, r.nextInt(30) == 0)
                d.close(); d.leftover()
            }
            val ws = WebSocketDecoder(1, r.nextBoolean(), deflate = true, noContextTakeover = r.nextBoolean())
            for (p in randomSplit(ByteArray(r.nextInt(400)).also { r.nextBytes(it) }, r, 20)) ws.feed(p, 1)
            ws.pending(); ws.release()
        }
    }

    @Test fun `conservacion de bytes cuando nada llega a decodificarse`() {
        for (seed in 1..200) {
            val r = Random(seed.toLong())
            // (a) basura sin protocolo: todo sale como crudo
            val junk = ByteArray(1 + r.nextInt(3000)).also { r.nextBytes(it); it[0] = 0 }
            val a = ConnectionAssembler()
            var raw = 0L
            for (p in randomSplit(junk, r, 200)) raw += a.feed(ch(true, p)).filterIsInstance<RawChunk>().sumOf { it.bytes.size.toLong() }
            raw += a.close(1).filterIsInstance<RawChunk>().sumOf { it.bytes.size.toLong() }
            assertEquals(junk.size.toLong(), raw)

            // (b) cabecera H1 que nunca termina: el cierre devuelve todos los bytes
            val body = ByteArray(r.nextInt(3000)).also { r.nextBytes(it); for (k in it.indices) if (it[k] == 13.toByte()) it[k] = 120 }
            val input = cat("GET / HTTP/1.1\r\nX: ".toByteArray(), body)
            val b = ConnectionAssembler()
            var raw2 = 0L
            for (p in randomSplit(input, r, 100)) raw2 += b.feed(ch(true, p)).filterIsInstance<RawChunk>().sumOf { it.bytes.size.toLong() }
            raw2 += b.close(1).filterIsInstance<RawChunk>().sumOf { it.bytes.size.toLong() }
            assertEquals(input.size.toLong(), raw2)
        }
    }
}
