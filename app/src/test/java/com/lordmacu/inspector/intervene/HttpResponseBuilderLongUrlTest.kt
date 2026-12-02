package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.net.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HttpResponseBuilderLongUrlTest {
    private fun x(url: String) = HttpExchange(1, "GET", url, 200, emptyList(), emptyList(), ByteArray(0), "ok".toByteArray(), 0, 1, false)

    @Test
    fun longQueryIsDropped() {
        val url = "https://a.com/api/v1/items?q=" + "x".repeat(800)
        val p = HttpResponseBuilder.fromExchange(x(url)).pattern
        assertEquals("https://a.com/api/v1/items*", p)
        assertTrue(UrlPattern.matches(p, url))
    }

    @Test
    fun longPathIsCutAtASegment() {
        val url = "https://a.com/" + "seg/".repeat(200) + "fin"
        val p = HttpResponseBuilder.fromExchange(x(url)).pattern
        assertTrue(p.endsWith("/*") && p.toByteArray().size <= 512 && p.startsWith("https://a.com/seg/"))
        assertTrue(UrlPattern.matches(p, url))
        assertEquals("https://a.com/c", HttpResponseBuilder.fromExchange(x("https://a.com/c")).pattern)
    }

    @Test
    fun authorityTooLongThrowsInSpanish() {
        try { HttpResponseBuilder.fromExchange(x("https://" + "h".repeat(600) + ".com/a")); fail() }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("demasiado larga")) }
    }
}
