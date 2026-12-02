package com.lordmacu.inspector.intervene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConditionTextTest {
    @Test
    fun sharedCases() {
        val lines = javaClass.getResourceAsStream("/intervene/conditions.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(lines.size > 20)
        for (l in lines) {
            val verdict = l.substringBefore(' ')
            val cond = l.substringAfter(' ', "")
            assertEquals(l, verdict == "ok", ConditionText.isValid(cond))
        }
    }

    @Test
    fun emptyMeansNoCondition() {
        assertTrue(ConditionText.isValid(""))
    }
}
