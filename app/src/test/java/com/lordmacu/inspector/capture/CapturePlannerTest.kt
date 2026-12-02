package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.HookLine
import com.lordmacu.inspector.mapping.deob
import org.junit.Assert.*
import org.junit.Test

class CapturePlannerTest {
    private val d = deob()
    private val calc = CaptureConfig("com.example.app.util.Helper", "calc")

    @Test fun realToObfuscatedWithSampleMapping() {
        // calc(int) y calc(String) comparten el nombre ofuscado `a`: una sola línea
        val l = CapturePlanner.lines(calc, d).single()
        assertTrue(l, l.startsWith("La/a;|a|*|capture|cap.Helper.calc|this*3,args*3|ret*3|"))
        assertEquals(calc.defaultLine(), CapturePlanner.lines(calc, null).single())
    }

    @Test fun exactSigTranslated() {
        val l = CapturePlanner.lines(calc.copy(realSig = "(I)I"), d).single()
        assertTrue(l, l.startsWith("La/a;|a|(I)I|capture|cap.Helper.calc|"))
    }

    @Test fun overloadsWithDifferentObfNamesGiveTwoLines() {
        val m = "x.Y -> p.q:\n    void go(int) -> a\n    void go(java.lang.String) -> b\n"
        val ls = CapturePlanner.lines(CaptureConfig("x.Y", "go"), deob(m))
        assertEquals(2, ls.size)
        assertTrue(ls.all { it.contains("|capture|cap.Y.go|") })
        assertEquals(setOf("Lp/q;|a|*", "Lp/q;|b|*"), ls.map { it.substringBefore("|capture") }.toSet())
        assertTrue(CapturePlanner.lines(CaptureConfig("x.Y", "noExiste"), deob(m)).isEmpty())
    }

    @Test fun noStepsGivesNoLines() {
        assertTrue(CapturePlanner.lines(calc.copy(copyThis = false, copyArgs = false, copyRet = false), d).isEmpty())
    }

    @Test fun everyLineValid() {
        val cfgs = listOf(
            calc, calc.copy(realSig = "(I)I", on = false), calc.copy(copyThis = false), calc.copy(copyArgs = false, copyRet = false),
            calc.copy(depth = 8, perSec = 1000, burst = 1000, nodes = 1024, bytes = 60000, ms = 20), calc.copy(depth = 50, ms = 0),
            CaptureConfig("com.example.app.MainActivity", "<init>"), CaptureConfig("com.lordmacu.fixture.mem.Sesion", "iniciar"),
            CaptureConfig("a.b.Kt\$Inner", "getX-impl"),
        )
        var n = 0
        for (c in cfgs) for (dd in listOf(null, d)) for (l in CapturePlanner.lines(c, dd)) { n++; assertTrue(l, HookLine.isValid(l)) }
        assertTrue(n >= 10)
    }
}
