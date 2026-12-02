package com.lordmacu.inspector.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetraceTest {
    private val tail = """
com.lordmacu.fixture.extra.Validador -> a.z:
# {"id":"sourceFile","fileName":"Validador.kt"}
    5:5:void validar(int):42:42 -> a
com.x.Foo -> a.q:
    # {"id":"com.android.tools.r8.synthesized"}
# {"id":"sourceFile","fileName":"Foo.kt"}
    0:0:void zero():5:5 -> a
    1:2:void com.x.Lib.inl():20:21 -> b
    1:2:void viaFoo():10:11 -> b
com.x.FooKt -> a.r:
# {"id":"sourceFile","fileName":"Foo.kt"}
    void top() -> a
com.x.Lib -> a.s:
# {"id":"sourceFile","fileName":"Lib.java"}
com.x.Outer${'$'}Inner -> a.t:
    void m() -> a
"""
    private val d = deob(sample() + tail)

    @Test fun inlinedFrameExpandsToTwo() {
        val f = Retrace.frames(d, "La/a;", "b", 2)
        assertEquals(listOf("com.example.app.util.Other.helper", "com.example.app.util.Helper.work"), f.map { it.cls + "." + it.method })
        assertEquals(listOf(101, 50), f.map { it.line })
        assertTrue(f.none { it.ambiguous })
    }

    @Test fun lineOutsideRangesGivesCandidates() {
        val f = Retrace.frames(d, "La/a;", "b", 99)
        assertEquals(2, f.size); assertTrue(f.all { it.ambiguous && it.line == null })
    }

    @Test fun noLineInfoMarksAmbiguous() {
        val f = Retrace.fromHook(d, "a.a.b", 0)
        assertEquals(listOf("com.example.app.util.Other.helper(Other) | com.example.app.util.Helper.work(Helper) (ambiguo)"), Retrace.format(f))
        // un solo candidato real (calc se repite con otra firma) no es ambiguo
        assertTrue(Retrace.frames(d, "La/a;", "a", null).single().let { !it.ambiguous && it.method == "calc" })
    }

    @Test fun unknownClassReturnsObfuscatedAsIs() {
        assertEquals(listOf("x.y.Z.m(Z:7)"), Retrace.format(Retrace.frames(d, "Lx/y/Z;", "m", 7)))
    }

    @Test fun noMappingKeepsRawText() {
        assertEquals(listOf("a.b.c.m(c:3)"), Retrace.format(Retrace.fromHook(null, "a.b.c.m", 3)))
        assertEquals(listOf("a.b.c.m(c)"), Retrace.format(Retrace.fromHook(null, "a.b.c.m", -1)))
    }

    @Test fun fromHookSplitsClassAtLastDot() {
        val f = Retrace.fromHook(d, "a.z.a", 5).single()
        assertEquals("com.lordmacu.fixture.extra.Validador", f.cls); assertEquals("validar", f.method)
    }

    @Test fun fixtureSampleValidador() {
        assertEquals(listOf("com.lordmacu.fixture.extra.Validador.validar(Validador.kt:42)"), Retrace.format(Retrace.fromHook(d, "a.z.a", 5)))
    }

    @Test fun withoutSourceFileFallsBackToSimpleName() {
        assertNull(d.sourceFile("com.example.app.util.Helper"))
        assertEquals("Validador.kt", d.sourceFile("com.lordmacu.fixture.extra.Validador"))
    }

    @Test fun methodMissingKeepsSourceFile() {
        assertEquals(listOf("com.lordmacu.fixture.extra.Validador.nope(Validador.kt:3)"),
            Retrace.format(Retrace.frames(d, "La/z;", "nope", 3)))
    }

    @Test fun nestedWithoutSourceFileUsesOuterName() {
        assertEquals(listOf("com.x.Outer${'$'}Inner.m(Outer)"), Retrace.format(Retrace.fromHook(d, "a.t.a", 0)))
    }

    @Test fun kotlinFacadeUsesMappingFile() {
        assertEquals(listOf("com.x.FooKt.top(Foo.kt)"), Retrace.format(Retrace.fromHook(d, "a.r.a", 0)))
    }

    @Test fun inlinedCalleeKeepsItsOwnFile() {
        assertEquals(listOf("com.x.Lib.inl(Lib.java:20)", "com.x.Foo.viaFoo(Foo.kt:10)"), Retrace.format(Retrace.fromHook(d, "a.q.b", 1)))
    }

    @Test fun lineZeroWithZeroRangeMapping() {
        assertEquals(listOf("com.x.Foo.zero(Foo.kt)"), Retrace.format(Retrace.fromHook(d, "a.q.a", 0)))
    }

    @Test fun dexPcIsUsedWhenLineIsMissing() {
        // R8 sin LineNumberTable: el rango del mapping es el pc (aquí 1:2 de `b` en a.q) y el frame sale resuelto.
        assertEquals(listOf("com.x.Lib.inl(Lib.java:20)", "com.x.Foo.viaFoo(Foo.kt:10)"), Retrace.format(Retrace.fromHook(d, "a.q.b", -1, 1)))
        // un método sin rangos no se resuelve con el pc (no hay línea que inventar)
        assertEquals(listOf("com.x.Foo.zero(Foo.kt)"), Retrace.format(Retrace.fromHook(d, "a.q.a", -1, 77)))
    }

    @Test fun lineWinsOverPc() {
        assertEquals(listOf("com.x.Lib.inl(Lib.java:21)", "com.x.Foo.viaFoo(Foo.kt:11)"), Retrace.format(Retrace.fromHook(d, "a.q.b", 2, 99999)))
    }

    @Test fun pcOutsideRangesGivesCandidates() {
        assertEquals(listOf("com.x.Lib.inl(Lib.java) | com.x.Foo.viaFoo(Foo.kt) (ambiguo)"), Retrace.format(Retrace.fromHook(d, "a.q.b", -1, 99)))
    }

    @Test fun lineZeroOmitsLineAndMixKeepsStackOrder() {
        fun f(m: String, line: Int?, amb: Boolean = false) = RetracedFrame("a.B", m, "B.kt", line, amb)
        assertEquals(
            listOf("a.B.m1(B.kt)", "a.B.m2(B.kt:3)", "a.B.m3(B.kt) | a.B.m4(B.kt) (ambiguo)", "a.B.m5(B.kt:4)"),
            Retrace.format(listOf(f("m1", 0), f("m2", 3), f("m3", null, true), f("m4", null, true), f("m5", 4))),
        )
    }
}
