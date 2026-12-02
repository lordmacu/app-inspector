package com.lordmacu.inspector.memory

import com.lordmacu.inspector.wire.HistoRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoDiffTest {
    private fun h(vararg r: Triple<String, Long, Long>) = HeapHisto(0, 0, 0, 0, 0, r.map { HistoRow(it.first, it.second, it.third) })

    @Test fun growthSortedByBytes() {
        val g = HistoDiff.diff(
            h(Triple("La;", 1, 10), Triple("Lb;", 1, 10), Triple("Lc;", 5, 50)),
            h(Triple("La;", 3, 30), Triple("Lb;", 2, 200), Triple("Lc;", 5, 50)),
        )
        assertEquals(listOf("Lb;", "La;"), g.map { it.classSig })  // Lc; no cambió
        assertEquals(190L, g[0].dBytes)
        assertEquals(1L, g[0].dCount)
    }

    @Test fun newClassMarked() {
        val g = HistoDiff.diff(h(), h(Triple("Ln;", 2, 20))).single()
        assertTrue(g.isNew)
        assertEquals(20L, g.dBytes)
    }

    @Test fun disappearedClassNegative() {
        val g = HistoDiff.diff(h(Triple("Lx;", 2, 20)), h()).single()
        assertFalse(g.isNew)
        assertEquals(-20L, g.dBytes)
        assertEquals(-2L, g.dCount)
    }
}
