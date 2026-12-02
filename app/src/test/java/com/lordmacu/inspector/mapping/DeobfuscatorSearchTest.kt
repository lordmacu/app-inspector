package com.lordmacu.inspector.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeobfuscatorSearchTest {
    @Test fun candidatesByRealSubstring() {
        val d = deob()
        val h = d.obfCandidates("HELPER")
        assertEquals(setOf("La/a;"), h.classSigs)          // com.example.app.util.Helper
        assertTrue(("La/a;" to "e") in h.methods)           // helper2
        val w = d.obfCandidates("work")
        assertTrue(w.classSigs.isEmpty())
        assertTrue(("La/a;" to "b") in w.methods && ("La/a;" to "e") in w.methods)
        assertFalse(("La/a;" to "a") in w.methods)
        val none = d.obfCandidates("zzz")
        assertTrue(none.classSigs.isEmpty() && none.methods.isEmpty())
    }
}
