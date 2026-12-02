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

    @Test fun shortMsgIsNotJank() {
        assertEquals(emptyList<Jank>(), JankDetector.detect(1, emptyList(), listOf(run(1, 0, 10))))
    }

    @Test fun unclosedRunCountsUntilLastTs() {
        val open = AsyncEdge("msg", 1, 9, 0, 1, 100 * ms, null)
        val j = JankDetector.detect(1, listOf(f(1, 5, 1, 120, 130)), listOf(open), mainLastTs = 500 * ms)
        assertEquals(1, j.size); assertEquals(500 * ms, j[0].endTs); assertEquals(0, j[0].source)
        // sin mainLastTs: el último ts conocido del hilo (fin del marco más tardío)
        assertEquals(190 * ms, JankDetector.detect(1, listOf(f(1, 5, 1, 120, 190)), listOf(open))[0].endTs)
    }

    @Test fun rootFrameOutsideAnyRunIsStillAJank() {
        // hay un msg run corto, pero un marco raíz largo fuera de él (mensaje nativo sin gancho) no se pierde
        val j = JankDetector.detect(1, listOf(f(1, 9, 0, 200, 300)), listOf(run(1, 0, 5)))
        assertEquals(1, j.size); assertEquals(1, j[0].source); assertEquals(9L, j[0].responsibleKey)
    }

    @Test fun nestedRunsCountOnceAsOuter() {
        val j = JankDetector.detect(1, emptyList(), listOf(run(1, 0, 100), run(1, 10, 90)))
        assertEquals(1, j.size); assertEquals(100 * ms, j[0].endTs)
    }

    @Test fun startToleranceKeepsRootFrameStartingSlightlyBefore() {
        val early = FrameSpan(1, 1, 0, -500_000L, 80 * ms)   // el Enter del marco quedó 0,5 ms antes del gancho msg.run
        assertEquals(1L, JankDetector.detect(1, listOf(early), listOf(run(1, 0, 80)))[0].responsibleKey)
    }

    @Test fun smallThresholdWarnsInsteadOfThrowing() {
        val r = JankDetector.analyze(1, emptyList(), emptyList(), thresholdNs = 4_000_000)
        assertEquals(true, r.warning != null); assertNull(JankDetector.analyze(1, emptyList(), emptyList()).warning)
    }

    @Test fun unclosedRunMidSessionEndsAtNextRunAndIsFlagged() {
        val open = AsyncEdge("msg", 1, 9, 0, 1, 100 * ms, null)
        val j = JankDetector.detect(1, emptyList(), listOf(open, run(1, 300, 305), run(1, 400, 405)), mainLastTs = 10_000 * ms)
        assertEquals(1, j.size); assertEquals(305 * ms, j[0].endTs); assertEquals(true, j[0].unclosed)
        assertEquals(false, JankDetector.detect(1, emptyList(), listOf(run(1, 0, 80)))[0].unclosed)
    }

    @Test fun noCoveringFrameMeansNullResponsible() {
        assertNull(JankDetector.detect(1, emptyList(), listOf(run(1, 0, 80)))[0].responsibleKey)
    }
}
