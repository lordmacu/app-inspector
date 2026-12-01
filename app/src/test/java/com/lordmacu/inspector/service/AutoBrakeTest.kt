package com.lordmacu.inspector.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoBrakeTest {
    @Test fun firesOnceAfterSustainedOverload() {
        val b = AutoBrake(limitPerSec = 3000, sustainMs = 2000)
        assertNull(b.sample(0, 0))
        var fired = 0
        var t = 0L
        var c = 0L
        repeat(20) {
            t += 250; c += 2500 // 10 000 ev/s
            b.sample(t, c)?.let { r -> fired++; assertEquals(10_000L, r) }
        }
        assertEquals(1, fired)
    }

    @Test fun shortBurstDoesNotFire() {
        val b = AutoBrake(limitPerSec = 3000, sustainMs = 2000)
        b.sample(0, 0)
        assertNull(b.sample(1000, 10_000)) // 1 s alto
        assertNull(b.sample(2000, 10_100)) // baja: reinicia la ventana
        assertNull(b.sample(3000, 20_100)) // 1 s alto otra vez
    }

    @Test fun rearmAllowsFiringAgain() {
        val b = AutoBrake(limitPerSec = 100, sustainMs = 1000)
        b.sample(0, 0)
        b.sample(500, 1000)
        assertEquals(2000L, b.sample(1000, 2000))
        assertNull(b.sample(1500, 3000))
        b.rearm()
        b.sample(2000, 4000)
        assertEquals(2000L, b.sample(2500, 5000))
    }

    @Test fun noticeText() {
        assertEquals("Captura pausada automáticamente (4500 ev/s): usa filtros o Silenciar", AutoBrake.notice(4500))
    }
}
