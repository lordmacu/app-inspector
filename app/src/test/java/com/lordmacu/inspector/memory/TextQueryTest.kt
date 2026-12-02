package com.lordmacu.inspector.memory

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TextQueryTest {
    private fun msg(q: String, hex: Boolean): String = try { TextQuery.pattern(q, hex); fail(); "" } catch (e: IllegalArgumentException) { e.message!! }

    @Test fun utf8ByDefault() = assertArrayEquals("añ".toByteArray(), TextQuery.pattern("añ", false))

    @Test fun hexWithAndWithoutSpaces() {
        assertArrayEquals(byteArrayOf(0x63, 0x6f, 0x72), TextQuery.pattern("636f72", true))
        assertArrayEquals(byteArrayOf(0x63, 0x6f, 0x72), TextQuery.pattern("63 6F 72", true))
    }

    @Test fun badHexRejectedInSpanish() {
        assertTrue(msg("6z", true).startsWith("Hex inválido: "))
        assertTrue(msg("636", true).startsWith("Hex inválido: "))
    }

    @Test fun emptyOrTooLongRejected() {
        msg("", false); msg("  ", true); msg("a".repeat(257), false)
        assertEquals(256, TextQuery.pattern("a".repeat(256), false).size)
    }
}
