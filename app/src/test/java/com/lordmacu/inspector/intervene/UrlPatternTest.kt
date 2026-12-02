package com.lordmacu.inspector.intervene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UrlPatternTest {
    @Test
    fun sharedCases() {
        // Archivo compartido con urlpattern_test.cpp (los tests corren en app/).
        val lines = File("../agent/test/data/urlpatterns.txt").readLines().filter { it.startsWith("ok ") || it.startsWith("no ") }
        assertTrue(lines.size > 10)
        for (l in lines) {
            val (verdict, pattern, url) = l.split(' ', limit = 3)
            assertEquals(l, verdict == "ok", UrlPattern.matches(pattern, url))
        }
    }

    @Test
    fun mayMatchHost() {
        // Tabla espejo de TEST_CASE("patternMayMatchHost") en agent/test/urlpattern_test.cpp.
        val t = UrlPattern::mayMatchHost
        assertTrue(t("*/config", "127.0.0.1:4430"))
        assertTrue(t("*", "x.com:443"))
        assertTrue(t("https://*.ejemplo.com/*", "api.ejemplo.com:443"))
        assertFalse(t("https://*.ejemplo.com/*", "otro.com:443"))
        assertTrue(t("https://API.ejemplo.com/x", "api.ejemplo.com:443"))
        assertTrue(t("https://127.0.0.1:4430/config", "127.0.0.1:4430"))
        assertFalse(t("https://127.0.0.1:4430/config", "127.0.0.1:4431"))
        assertTrue(t("https://raw.githubusercontent.com/*", "raw.githubusercontent.com:443"))
        assertTrue(t("http*://x.com/a", "x.com:443"))
        assertFalse(t("ftp*", "x.com:21"))
        assertFalse(t("sin-comodin", "x.com:443"))
    }
}
