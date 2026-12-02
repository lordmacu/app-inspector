package com.lordmacu.inspector.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionDiffTest {
    private fun inp(
        v: String = "1", m: Map<String, Long> = mapOf("a.B.m" to 5L), s: Map<String, Int> = mapOf("Main" to 1),
        e: Map<String, Set<Int>> = mapOf("GET h/x" to setOf(200)), x: Set<String> = emptySet(), map: Boolean = false,
    ) = DiffInput(v, m, s, e, x, map, 1)

    @Test fun selfDiffIsEmpty() {
        val a = inp(m = mapOf("a.B.m" to 50L), x = setOf("E: boom"))
        assertEquals(SessionDiff.diff(a, a), SessionDiff.diff(a, a).copy())
        val d = SessionDiff.diff(a, a)
        assertNull(d.warning)
        assertEquals(DiffResult(null, listOf(), listOf(), listOf(), listOf(), listOf(), listOf(), listOf(), listOf(), listOf(), listOf(), listOf()), d)
    }

    @Test fun methodOnlyInB() {
        val d = SessionDiff.diff(inp(), inp(m = mapOf("a.B.m" to 5L, "x.Cadena.extra" to 1L)))
        assertEquals(listOf("x.Cadena.extra"), d.methodsOnlyB); assertEquals(listOf<String>(), d.methodsOnlyA)
    }

    @Test fun classesDerivedFromMethods() {
        val d = SessionDiff.diff(inp(), inp(m = mapOf("a.B.m" to 5L, "a.B.n" to 1L, "x.C.z" to 1L)))
        assertEquals(listOf("x.C"), d.classesOnlyB)  // a.B ya estaba
    }

    @Test fun countChangeNeedsRatioAndDelta() {
        fun ch(b: Long) = SessionDiff.diff(inp(), inp(m = mapOf("a.B.m" to b))).callChanges
        assertEquals(emptyList<CallChange>(), ch(12)); assertEquals(listOf(CallChange("a.B.m", 5, 20)), ch(20))
        // más del doble pero con diferencia pequeña tampoco: 1 → 3
        assertEquals(emptyList<CallChange>(), SessionDiff.diff(inp(m = mapOf("m" to 1L)), inp(m = mapOf("m" to 3L))).callChanges)
        // bajada simétrica
        assertEquals(1, SessionDiff.diff(inp(m = mapOf("m" to 100L)), inp(m = mapOf("m" to 10L))).callChanges.size)
    }

    @Test fun endpointNewAndStatusChanged() {
        val a = inp(e = mapOf("GET 127.0.0.1/x" to setOf(200), "GET 127.0.0.1/token" to setOf(200)))
        val b = inp(e = mapOf("GET 127.0.0.1/x" to setOf(500), "GET 127.0.0.1/token" to setOf(200), "GET 127.0.0.1/token2" to setOf(200)))
        val d = SessionDiff.diff(a, b)
        assertEquals(listOf("GET 127.0.0.1/token2"), d.endpointsNew)
        assertEquals(listOf(StatusChange("GET 127.0.0.1/x", setOf(200), setOf(500))), d.statusChanged)
        assertEquals(listOf("GET 127.0.0.1/token2"), SessionDiff.diff(b, a).endpointsMissing)
    }

    @Test fun screensNewAndMissing() {
        val d = SessionDiff.diff(inp(s = mapOf("Main" to 1, "Old" to 2)), inp(s = mapOf("Main" to 1, "Detalle" to 1)))
        assertEquals(listOf("Detalle"), d.screensNew); assertEquals(listOf("Old"), d.screensMissing)
    }

    @Test fun newExceptionByClassAndMessage() {
        val d = SessionDiff.diff(inp(x = setOf("IOException: a")), inp(x = setOf("IOException: a", "IOException: b")))
        assertEquals(listOf("IOException: b"), d.exceptionsNew)
    }

    @Test fun differentVersionsWithoutMappingWarns() {
        val d = SessionDiff.diff(inp(v = "1"), inp(v = "2"))
        assertEquals("Nombres ofuscados de versiones distintas: la comparación puede no valer", d.warning)
        assertNull(SessionDiff.diff(inp(v = "1"), inp(v = "1")).warning)
    }

    @Test fun withMappingComparesRealNames() {
        assertNull(SessionDiff.diff(inp(v = "1", map = true), inp(v = "2", map = true)).warning)
        assertEquals(SessionDiff.OBFUSCATION_WARNING, SessionDiff.diff(inp(v = "1", map = true), inp(v = "2", map = false)).warning)
    }

    @Test fun countsAreNormalisedByDuration() {
        val a = inp(m = mapOf("m" to 100L)).copy(durationNs = 10)
        val b = inp(m = mapOf("m" to 200L)).copy(durationNs = 20)   // el doble de larga, mismo ritmo
        assertEquals(emptyList<CallChange>(), SessionDiff.diff(a, b).callChanges)
        assertEquals(1, SessionDiff.diff(a, b.copy(durationNs = 10)).callChanges.size)
    }

    @Test fun truncationIsFlagged() {
        val big = (0 until SessionDiff.MAX_ITEMS + 5).associate { "p.C$it.m" to 1L }
        val d = SessionDiff.diff(inp(m = emptyMap()), inp(m = big))
        assertEquals(SessionDiff.MAX_ITEMS, d.methodsOnlyB.size); assertEquals(true, d.truncated)
        assertEquals(false, SessionDiff.diff(inp(), inp()).truncated)
    }
}
