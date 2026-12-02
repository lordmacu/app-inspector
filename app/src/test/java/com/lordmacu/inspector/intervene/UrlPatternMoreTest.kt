package com.lordmacu.inspector.intervene

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlPatternMoreTest {
    @Test
    fun noPortOnOneSide() {
        // Espejo de las líneas de "patron vacio, autoridad que no cruza la ruta y sin puerto" en urlpattern_test.cpp.
        val t = UrlPattern::mayMatchHost
        assertTrue(t("https://127.0.0.1:4430/config", "127.0.0.1"))
        assertTrue(t("https://api.ejemplo.com/*", "api.ejemplo.com"))
        assertTrue(t("https://api.ejemplo.com/*", "api.ejemplo.com:8443"))
        assertFalse(t("https://api.ejemplo.com/*", "evil.com"))
        assertFalse(t("https://*.ejemplo.com/*", "evil.com:443"))
        assertTrue(t("https://*", "cualquiera.com:443"))
        assertTrue(t("https://[::1]:443/x", "[::1]:443"))
        assertTrue(t("https://[::1]/x", "[::1]"))
        assertFalse(t("", "x.com:443"))
    }

    @Test
    fun emptyPatternAndAuthorityDoesNotCrossPath() {
        assertFalse(UrlPattern.matches("", "https://x.com/a"))
        assertTrue(UrlPattern.matches("", ""))
        assertTrue(UrlPattern.matches("https://*", "https://x.com/a/b?q=1"))
        assertFalse(UrlPattern.matches("https://*/config", "https://evil.com/a/config"))
    }
}

class UrlPatternLongUrlTest {
    @org.junit.Test
    fun urlOver8KiBMatchesNothing() {
        val big = "https://x.com/" + "a".repeat(9000)
        org.junit.Assert.assertFalse(UrlPattern.matches("*", big))
        org.junit.Assert.assertFalse(UrlPattern.matches("https://x.com/*", big))
        org.junit.Assert.assertTrue(UrlPattern.matches("https://x.com/*", "https://x.com/" + "a".repeat(100)))
    }
}
