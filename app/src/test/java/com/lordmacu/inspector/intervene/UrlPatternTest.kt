package com.lordmacu.inspector.intervene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlPatternTest {
    @Test
    fun sharedCases() {
        val lines = javaClass.getResourceAsStream("/intervene/urlpatterns.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(lines.size > 10)
        for (l in lines) {
            val (verdict, pattern, url) = l.split(' ', limit = 3)
            assertEquals(l, verdict == "ok", UrlPattern.matches(pattern, url))
        }
    }

    @Test
    fun mayMatchHost() {
        assertTrue(UrlPattern.mayMatchHost("https://*.ejemplo.com/*", "api.ejemplo.com:443"))
        assertTrue(UrlPattern.mayMatchHost("https://api.ejemplo.com/*", "API.ejemplo.com"))
        assertFalse(UrlPattern.mayMatchHost("https://*.ejemplo.com/*", "otro.com:443"))
        assertFalse(UrlPattern.mayMatchHost("https://a.com:8443/*", "a.com:443"))
        assertTrue(UrlPattern.mayMatchHost("*/config", "lo-que-sea.com:443"))
    }
}
