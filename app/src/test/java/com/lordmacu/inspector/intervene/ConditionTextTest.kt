package com.lordmacu.inspector.intervene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConditionTextTest {
    @Test
    fun sharedCases() {
        // Archivo compartido con ivcond_test.cpp (los tests corren en app/).
        val lines = File("../agent/test/data/conditions.txt").readLines().filter { it.startsWith("ok ") || it.startsWith("bad ") }
        assertTrue(lines.size > 40)
        for (l in lines) {
            val ok = l.startsWith("ok ")
            assertEquals(l, ok, ConditionText.isValid(l.substring(if (ok) 3 else 4)))
        }
    }

    @Test
    fun emptyMeansNoCondition() {
        assertTrue(ConditionText.isValid(""))
    }
}
