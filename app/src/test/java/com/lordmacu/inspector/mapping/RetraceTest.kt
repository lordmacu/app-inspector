package com.lordmacu.inspector.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetraceTest {
    private val validador = "com.lordmacu.fixture.extra.Validador -> a.z:\n" +
        "# {\"id\":\"sourceFile\",\"fileName\":\"Validador.kt\"}\n" +
        "    5:5:void validar(int):42:42 -> a\n"
    private val d = deob(sample() + validadorTail())
    private fun validadorTail() = validador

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
        assertEquals(listOf("com.example.app.util.Other.helper(Other) (ambiguo)", "com.example.app.util.Helper.work(Helper) (ambiguo)"), Retrace.format(f))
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
}
