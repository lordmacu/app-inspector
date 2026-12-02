package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.net.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HttpResponseBuilderMoreTest {
    private fun rejects(f: () -> Unit) = try { f(); fail() } catch (_: IllegalArgumentException) {}

    @Test
    fun capAppliesToWholeResponse() {
        val head = "HTTP/1.1 200 OK\r\nContent-Length: 4194304\r\nConnection: close\r\n\r\n".length
        val exact = ByteArray(4 * 1024 * 1024 - head)
        assertEquals(4 * 1024 * 1024, HttpResponseBuilder.build(200, null, emptyList(), exact).size)
        rejects { HttpResponseBuilder.build(200, null, emptyList(), ByteArray(exact.size + 1)) }
        rejects { HttpResponseBuilder.build(200, null, emptyList(), ByteArray(4 * 1024 * 1024)) } // cuerpo justo + cabeceras
    }

    @Test
    fun h2PseudoHeadersDroppedAndTruncatedRefused() {
        fun x(truncated: Boolean) = HttpExchange(
            1, "GET", "https://a.com/c", 200, emptyList(),
            listOf(":status" to "200", "content-type" to "text/plain", "content-encoding" to "gzip"),
            ByteArray(0), "ok".toByteArray(), 0, 1, truncated, "h2",
        )
        val spec = HttpResponseBuilder.fromExchange(x(false))
        assertEquals(listOf("content-type" to "text/plain"), spec.headers)
        HttpResponseBuilder.build(spec.status, null, spec.headers, spec.body)
        rejects { HttpResponseBuilder.fromExchange(x(true)) }
    }

    @Test
    fun strictStatusAndHeaders() {
        for (s in listOf(100, 101, 199, 600)) rejects { HttpResponseBuilder.build(s, null, emptyList(), ByteArray(0)) }
        rejects { HttpResponseBuilder.build(200, null, listOf("X\tY" to "1"), ByteArray(0)) }
        rejects { HttpResponseBuilder.build(200, null, listOf("X" to "a\u0000b"), ByteArray(0)) }
        rejects { HttpResponseBuilder.build(200, null, listOf("X" to "ñ€"), ByteArray(0)) }   // fuera de Latin-1: error, no '?'
        rejects { HttpResponseBuilder.build(200, "ok\r\nX: y", emptyList(), ByteArray(0)) }
        val r = String(HttpResponseBuilder.build(200, null, listOf("X-Ñ".replace("Ñ", "n") to "ñ\tb"), ByteArray(0)), Charsets.ISO_8859_1)
        assertTrue(r.contains("X-n: ñ\tb\r\n"))
    }

    @Test
    fun netRuleSpecEqualsByContentAndLimits() {
        val a = NetRuleSpec("GET", "*/c", 200, emptyList(), byteArrayOf(1, 2))
        val b = NetRuleSpec("GET", "*/c", 200, emptyList(), byteArrayOf(1, 2))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, a.copy(body = byteArrayOf(1, 3)))
        assertFalse(a == a.copy(once = true))
        rejects { NetRuleSpec("GET", "*".repeat(2049), 200, emptyList(), ByteArray(0)) }
        rejects { NetRuleSpec("G".repeat(17), "*", 200, emptyList(), ByteArray(0)) }
        NetRuleSpec("G".repeat(16), "*".repeat(2048), 200, emptyList(), ByteArray(0))
    }
}
