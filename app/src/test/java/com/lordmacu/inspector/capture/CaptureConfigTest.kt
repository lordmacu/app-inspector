package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.HookLine
import org.junit.Assert.*
import org.junit.Test

class CaptureConfigTest {
    private val base = CaptureConfig("com.lordmacu.fixture.mem.Sesion", "iniciar")

    @Test fun defaultLineGolden() {
        assertEquals(
            "Lcom/lordmacu/fixture/mem/Sesion;|iniciar|*|capture|${base.hookName()}|this*3,args*3|ret*3|nodos=128,campos=64,elems=32,bytes=16384,ms=2,porSeg=1000,rafaga=1000",
            base.defaultLine(),
        )
    }

    @Test fun hookMatchesFallsBackToCaseInsensitiveSubstring() {
        val h = "cap.RealBufferedSink_1.write.h0123456789abcdef"
        assertTrue(CaptureConfig.hookMatches(h, "bufferedsink"))
        assertTrue(CaptureConfig.hookMatches(h, "BufferedSink_1.wri"))
        assertTrue(CaptureConfig.hookMatches(h, "write"))  // comportamiento previo intacto
        assertFalse(CaptureConfig.hookMatches(h, "Otro"))
    }

    @Test fun offAddsOff() {
        assertTrue(base.copy(on = false).defaultLine().endsWith(",rafaga=1000,off"))
        assertFalse(base.defaultLine().contains("off"))
    }

    @Test fun noStackAddsNostackOption() {
        assertTrue(base.copy(stack = false).defaultLine().endsWith(",rafaga=1000,nostack"))
        assertTrue(base.copy(stack = false, on = false).defaultLine().endsWith(",off,nostack"))
        assertFalse(base.defaultLine().contains("nostack"))
        assertTrue(HookLine.isValid(base.copy(stack = false).defaultLine()))
    }

    @Test fun noStepsRejectedInSpanish() {
        assertEquals("Elige al menos this, argumentos o retorno", base.copy(copyThis = false, copyArgs = false, copyRet = false).error())
        assertNull(base.error()); assertNull(base.copy(copyThis = false, copyArgs = false).error())
    }

    @Test fun limitsClampedToSpec() {
        val c = base.copy(depth = 99, perSec = 0, burst = 5000, nodes = 9999, bytes = -1, ms = 100).clamped()
        assertEquals(listOf(8, 1, 1000, 1024, 1, 20), listOf(c.depth, c.perSec, c.burst, c.nodes, c.bytes, c.ms))
        assertTrue(HookLine.isValid(base.copy(depth = 0, ms = 0, nodes = 0).defaultLine()))
    }

}
