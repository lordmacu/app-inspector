package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.net.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HttpResponseBuilderTest {
    private fun text(b: ByteArray) = String(b, Charsets.ISO_8859_1)

    @Test
    fun contentLengthExactAndConnectionClose() {
        val body = "{\"modo\":\"falso\"}".toByteArray()
        val r = text(HttpResponseBuilder.build(200, null, listOf("Content-Type" to "application/json"), body))
        assertEquals(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n{\"modo\":\"falso\"}",
            r,
        )
    }

    @Test
    fun userEncodingHeadersDropped() {
        val r = text(
            HttpResponseBuilder.build(
                201, "Hecho",
                listOf("content-length" to "999", "Transfer-Encoding" to "chunked", "CONTENT-ENCODING" to "gzip", "Connection" to "keep-alive", "X-A" to "1"),
                "ab".toByteArray(),
            ),
        )
        assertEquals("HTTP/1.1 201 Hecho\r\nX-A: 1\r\nContent-Length: 2\r\nConnection: close\r\n\r\nab", r)
    }

    @Test
    fun fromExchangeUsesDecodedBody() {
        val x = HttpExchange(
            1, "GET", "https://a.com/config", 200, emptyList(),
            listOf("Content-Encoding" to "gzip", "Content-Length" to "20", "Content-Type" to "text/plain"),
            ByteArray(0), "plano".toByteArray(), 0, 1, false,
        )
        val spec = HttpResponseBuilder.fromExchange(x)
        assertEquals("GET", spec.method)
        assertEquals("https://a.com/config", spec.pattern)
        assertEquals(listOf("Content-Type" to "text/plain"), spec.headers)
        val r = text(HttpResponseBuilder.build(spec.status, null, spec.headers, spec.body))
        assertFalse(r.contains("Content-Encoding", ignoreCase = true))
        assertTrue(r.endsWith("Content-Length: 5\r\nConnection: close\r\n\r\nplano"))
    }

    @Test
    fun over4MiBRejected() {
        HttpResponseBuilder.build(200, null, emptyList(), ByteArray(4 * 1024 * 1024))
        try {
            HttpResponseBuilder.build(200, null, emptyList(), ByteArray(4 * 1024 * 1024 + 1))
            fail()
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun headerInjectionRejected() {
        try {
            HttpResponseBuilder.build(200, null, listOf("X" to "a\r\nSet-Cookie: b"), ByteArray(0))
            fail()
        } catch (_: IllegalArgumentException) {
        }
    }
}
