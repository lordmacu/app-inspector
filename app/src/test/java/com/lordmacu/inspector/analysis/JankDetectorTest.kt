package com.lordmacu.inspector.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JankDetectorTest {
    private val ms = 1_000_000L
    private fun f(tid: Int, key: Long, d: Int, s: Long, e: Long) = FrameSpan(tid, key, d, s * ms, e * ms)
    private fun run(tid: Int, s: Long, e: Long) = AsyncEdge("msg", 1, 9, 0, tid, s * ms, e * ms)

    // AlTocar.onClick(1) 0..80 contiene Lento.calcular(2) 10..75 y otro hijo corto (3) 76..79
    private val frames = listOf(f(1, 1, 0, 0, 80), f(1, 2, 1, 10, 75), f(1, 3, 1, 76, 79))

    @Test fun msgRunOver16msIsJank() {
        val j = JankDetector.detect(1, frames, listOf(run(1, 0, 80), run(1, 100, 110)))
        assertEquals(1, j.size); assertEquals(0, j[0].source); assertEquals(80 * ms, j[0].endTs)
    }

    @Test fun responsibleIsDeepestCoveringHalf() {
        val j = JankDetector.detect(1, frames, listOf(run(1, 0, 80)))
        assertEquals(2L, j[0].responsibleKey)  // calcular (65 ms) y no el de 3 ms, que no cubre la mitad
    }

    @Test fun noAsyncFallsBackToRootFrames() {
        val j = JankDetector.detect(1, frames, emptyList())
        assertEquals(1, j.size); assertEquals(1, j[0].source); assertEquals(2L, j[0].responsibleKey)
    }

    @Test fun otherThreadsIgnored() {
        val other = listOf(f(2, 7, 0, 0, 500))
        assertEquals(emptyList<Jank>(), JankDetector.detect(1, other, listOf(run(2, 0, 500))))
        assertEquals(emptyList<Jank>(), JankDetector.detect(1, other, emptyList()))
    }

    @Test fun shortMsgAndOpenRunAreNotJank() {
        val open = AsyncEdge("msg", 1, 9, 0, 1, 0, null)
        assertEquals(emptyList<Jank>(), JankDetector.detect(1, emptyList(), listOf(run(1, 0, 10), open)))
    }

    @Test fun noCoveringFrameMeansNullResponsible() {
        assertNull(JankDetector.detect(1, emptyList(), listOf(run(1, 0, 80)))[0].responsibleKey)
    }
}
