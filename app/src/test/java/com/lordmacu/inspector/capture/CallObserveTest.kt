package com.lordmacu.inspector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallObserveTest {
    private fun row(id: Long, tid: Int) = CaptureRow(id, 0, tid, "cap.A.b", "()V", 0, 0, 0, 0, "")

    @Test fun `espera a que deje de crecer y marca completo`() {
        var t = 0L
        var n = 0
        val s = CallObserve.settle({ n++; List(minOf(n, 3)) { row(it + 1L, 1) } }, { t += it }, { t })
        assertEquals(3, s.rows.size)
        assertTrue(s.complete)
        assertTrue(t >= CallObserve.MIN_MS)
    }

    @Test fun `sin filas tampoco corta antes del volcado del grabador`() {
        var t = 0L
        val s = CallObserve.settle({ emptyList() }, { t += it }, { t })
        assertTrue(s.complete); assertTrue(t >= CallObserve.MIN_MS)
    }

    @Test fun `si sigue creciendo vence el segundo y no es completo`() {
        var t = 0L
        var n = 0
        val s = CallObserve.settle({ List(++n) { row(it + 1L, 1) } }, { t += it }, { t })
        assertFalse(s.complete)
        assertTrue(t <= CallObserve.MAX_MS + CallObserve.POLL_MS)
    }

    @Test fun `con el tope de filas no se da por completo aunque deje de crecer`() {
        var t = 0L
        val s = CallObserve.settle({ List(3) { row(it + 1L, 1) } }, { t += it }, { t }, limit = 3)
        assertEquals(3, s.rows.size)
        assertFalse(s.complete)
        assertEquals(0L, t)
    }
}
