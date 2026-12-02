package com.lordmacu.inspector.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactTest {
    @Test fun textCappedAt512WithFlag() {
        assertEquals("hola" to false, Compact.text("hola"))
        assertEquals(512, Compact.text("x".repeat(512)).first.length)
        assertFalse(Compact.text("x".repeat(512)).second)
        val (t, cut) = Compact.text("y".repeat(600))
        assertEquals(512, t.length)
        assertTrue(cut)
        // no parte un par suplente
        val emoji = "a".repeat(511) + "😀" + "b"
        val (e, c2) = Compact.text(emoji)
        assertTrue(c2)
        assertEquals(511, e.length)
    }

    @Test fun pageDefaultsAndMax() {
        assertEquals(200, Compact.page(null, 200, 2000))
        assertEquals(2000, Compact.page(99999, 200, 2000))
        assertEquals(1, Compact.page(0, 200, 2000))
        assertEquals(5, Compact.page(5, 200, 2000))
        assertEquals(8 * 1024, Compact.MAX_BODY)
    }
}
