package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.HookLine
import org.junit.Assert.*
import org.junit.Test

class CaptureConfigTest {
    private val base = CaptureConfig("com.lordmacu.fixture.mem.Sesion", "iniciar")

    @Test fun defaultLineGolden() {
        assertEquals(
            "Lcom/lordmacu/fixture/mem/Sesion;|iniciar|*|capture|cap.Sesion.iniciar|this*3,args*3|ret*3|nodos=128,campos=64,elems=32,bytes=16384,ms=2,porSeg=1000,rafaga=1000",
            base.defaultLine(),
        )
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

    @Test fun hookMatchesTable() {
        val m = CaptureConfig.Companion::hookMatches
        assertTrue(m("cap.Foo.m", "Foo.m")); assertTrue(m("cap.Foo.m", "com.x.Foo.m"))
        assertTrue(m("cap.Foo.m_ab12cd", "m")); assertFalse(m("cap.Foo.m_ab12cd", "Foo.mm"))
        assertTrue(m("cap.Foo.m_ab12cd", "com.x.Foo.m"))
        assertTrue(m("capp.a.b_0f0f0f", "b")); assertFalse(m("capp.a.b_0f0f0f", "cap.Fo"))
        assertTrue(m("cap.Outer_In.m", "Outer\$In.m"))
        assertTrue(m("cap.Foo.m_ab12cd", "cap.Foo.m")); assertTrue(m("cap.Foo.m", "cap.Foo.m")); assertFalse(m("cap.Foo.mm", "cap.Foo.m"))
        assertFalse(m("cap.Foo.mm", "m")); assertFalse(m("cap.Bar.m", "Foo.m"))
        assertFalse(m("cap.Foo.m_extra", "cap.Foo.m")); assertFalse(m("capp.a.b_zzzzzz", "capp.a.b"))   // el sufijo ha de ser un hash de 6 hex
        assertTrue(m("cap.Foo.m_ab12cd", "m_ab12cd")); assertTrue(m("cap.Foo.m_ab12cd", "Foo.m_ab12cd"))  // método literal m_ab12cd (sin firma)
    }
}
