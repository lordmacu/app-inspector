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
        assertTrue(l, l.startsWith("La/a;|a|*|capture|${calc.hookName()}|this*3,args*3|ret*3|"))
        assertEquals(calc.defaultLine(), CapturePlanner.lines(calc, null).single())
    }

    @Test fun predicateConfigKeepsDexNamesEvenIfMappingKnowsClass() {
        val m = "x.Y -> p.q:\n    void go(int) -> a\n"
        val c = CaptureConfig("x.Y", "go", "(I)V", predicate = true)
        val l = CapturePlanner.lines(c, deob(m)).single()
        assertTrue(l, l.startsWith("Lx/Y;|go|(I)V|capture|"))  // nombres tal cual (ya son los del dex), sin traducir
    }

    @Test fun exactSigTranslated() {
        val l = CapturePlanner.lines(calc.copy(realSig = "(I)I"), d).single()
        assertTrue(l, l.startsWith("La/a;|a|(I)I|capture|cap.Helper.calc.h"))
    }

    @Test fun overloadsWithDifferentObfNamesGiveTwoLines() {
        val m = "x.Y -> p.q:\n    void go(int) -> a\n    void go(java.lang.String) -> b\n"
        val ls = CapturePlanner.lines(CaptureConfig("x.Y", "go"), deob(m))
        assertEquals(2, ls.size)
        assertTrue(ls.all { it.contains("|capture|${CaptureConfig("x.Y", "go").hookName()}|") })
        assertEquals(setOf("Lp/q;|a|*", "Lp/q;|b|*"), ls.map { it.substringBefore("|capture") }.toSet())
        assertTrue(CapturePlanner.lines(CaptureConfig("x.Y", "noExiste"), deob(m)).isEmpty())
    }

    @Test fun sharedObfNameGivesExactSignatureLines() {
        val m = "x.Y -> p.q:\n    int calc(int) -> a\n    void other(long) -> a\n    void solo(int) -> b\n"
        val l = CapturePlanner.lines(CaptureConfig("x.Y", "calc"), deob(m)).single()
        assertTrue(l, l.startsWith("Lp/q;|a|(I)I|capture|${CaptureConfig("x.Y", "calc").hookName()}|"))
        assertTrue(CapturePlanner.lines(CaptureConfig("x.Y", "solo"), deob(m)).single().startsWith("Lp/q;|b|*|"))
    }

    @Test fun methodNotInMappingGivesReason() {
        val p = CapturePlanner.plan(CaptureConfig("com.example.app.util.Helper", "noExiste"), d)
        assertTrue(p.lines.isEmpty()); assertEquals("Método no encontrado en el mapping", p.reason)
        assertEquals("Método no encontrado en el mapping", CapturePlanner.plan(calc.copy(realSig = "(J)J"), d).reason)
    }

    @Test fun grammarCharsInNamesGiveSpanishError() {
        for (c in listOf(calc.copy(realMethod = "a|b"), calc.copy(realClass = "a,b"), calc.copy(realSig = "(I)V\n"))) {
            assertTrue(CapturePlanner.plan(c, null).reason!!.startsWith("Nombre de clase, método o firma inválido"))
            assertTrue(CapturePlanner.lines(c, null).isEmpty())
        }
    }

    @Test fun hookNamesAreUnique() {
        val a = CaptureConfig("p.one.Util", "run"); val b = CaptureConfig("p.two.Util", "run")
        val names = CapturePlanner.planAll(listOf(a, b), null).map { it.second.lines.single().split('|')[4] }
        assertEquals(2, names.toSet().size)
        val s1 = calc.copy(realSig = "(I)I"); val s2 = calc.copy(realSig = "(Ljava/lang/String;)I")
        assertNotEquals(s1.hookName(), s2.hookName())
        assertEquals(a.hookName(), CapturePlanner.planAll(listOf(a), null).single().second.lines.single().split('|')[4])
        assertEquals(1, CapturePlanner.planAll(listOf(a, a.copy(depth = 2)), null).size) // misma clave: gana la última
        for ((_, p) in CapturePlanner.planAll(listOf(a, b, s1, s2), null)) for (l in p.lines) assertTrue(l, HookLine.isValid(l))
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
