package com.lordmacu.inspector.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReuseCutTest {
    private val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()
    private fun c(out: Boolean, b: ByteArray, id: Long = 1) = NetChunk(id, out, b, 1, true)

    private fun reqHdr(path: String) = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to path, ":authority" to "ex.com"))
    private val respHdr = hpackLiterals(listOf(":status" to "200"))

    @Test fun `SSL reutilizado con preface h2 nuevo reinicia la conexion`() {
        val client = cat(preface, h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 5, 1, reqHdr("/a")))
        val server = cat(h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 5, 1, respHdr))
        val a = ConnectionAssembler()
        a.feed(c(true, client))
        assertEquals("/a", (a.feed(c(false, server)).single() as HttpExchange).url.substringAfter("ex.com"))
        // misma clave sin evento de cierre: conexión nueva
        a.feed(c(true, client))
        val o = a.feed(c(false, server))
        assertEquals(200, (o.single() as HttpExchange).status)
    }

    @Test fun `H2 recorte dentro de un DATA se rellena y la conexion sigue`() {
        val data = h2Frame(0, 1, 1, ByteArray(100) { 'x'.code.toByte() })
        val head = cat(preface, h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 4, 1, reqHdr("/up")))
        val first = data.copyOf(19)
        val a = ConnectionAssembler()
        a.feed(c(true, head))
        a.feed(NetChunk(1, true, first, 1, true, truncated = true, origLen = 69))
        a.feed(c(true, data.copyOfRange(69, data.size)))
        val e = a.feed(c(false, cat(h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 5, 1, respHdr)))).single() as HttpExchange
        assertTrue(e.truncated)
        assertEquals(100, e.reqBody.size)
        // siguiente stream: sigue decodificando (no pasó a crudo)
        a.feed(c(true, h2Frame(1, 5, 3, reqHdr("/b"))))
        val e2 = a.feed(c(false, h2Frame(1, 5, 3, respHdr))).single() as HttpExchange
        assertFalse(e2.truncated)
    }

    @Test fun `HTTP1 recorte dentro de un chunk de cuerpo resincroniza`() {
        val a = ConnectionAssembler()
        a.feed(c(true, "GET /c HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n10\r\nabc".toByteArray()
        assertTrue(a.feed(NetChunk(1, false, head, 1, true, truncated = true, origLen = head.size + 5)).isEmpty())
        val e = a.feed(c(false, "defghijk\r\n0\r\n\r\n".toByteArray())).single() as HttpExchange
        assertTrue(e.truncated)
        assertEquals(11, e.respBody.size)
        a.feed(c(true, "GET /n HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()))
        assertFalse((a.feed(c(false, "HTTP/1.1 204 No Content\r\n\r\n".toByteArray())).single() as HttpExchange).truncated)
    }
}
