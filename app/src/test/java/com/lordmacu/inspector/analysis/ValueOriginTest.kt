package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Exit
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ValueOriginTest {
    private val names = mapOf(1L to "Origen.token", 2L to "Cadena.a", 3L to "Cadena.b", 4L to "Cadena.c", 5L to "Cadena.usar")
    private val nm: (Long) -> String = { names.getValue(it) }
    private fun s(v: String) = WireValue.Str(v, false)
    private fun exit(ts: Long, k: Long, v: String) = Exit(ts, 1, 0, k, false, s(v))
    private fun enter(ts: Long, k: Long, v: String) = Enter(ts, 1, 0, k, listOf(s(v)))
    private fun hits(vararg m: com.lordmacu.inspector.wire.AgentMessage) =
        m.flatMapIndexed { i, e -> ValueOrigin.hitsFromEvent(i + 1L, e, nm) }

    @Test fun fixtureTokenOriginIsReturnOfOrigenToken() {
        val r = ValueOrigin.analyze(
            "fx-origen-7731",
            hits(exit(10, 1, "fx-origen-7731"), enter(11, 2, "fx-origen-7731"), enter(12, 3, "fx-origen-7731"), enter(13, 4, "fx-origen-7731")),
        )
        assertEquals("← retorno de Origen.token", r.origin!!.label); assertFalse(r.outsideTrace)
        assertEquals(listOf("→ arg0 de Cadena.a", "→ arg0 de Cadena.b", "→ arg0 de Cadena.c"), r.path.map { it.label })
        assertEquals(4, r.total)
    }

    @Test fun networkOriginBeatsLaterTrace() {
        val x = HttpExchange(
            1, "GET", "https://127.0.0.1:1/token", 200, emptyList(), emptyList(), ByteArray(0),
            "{\"token\":\"fx-red-5521\"}".toByteArray(), 1, 20, false,
        )
        val all = ValueOrigin.hitsFromExchange(99, x) + hits(enter(30, 5, "fx-red-5521"))
        val r = ValueOrigin.analyze("fx-red-5521", all)
        assertEquals("respuesta de GET /token", r.origin!!.label); assertEquals(2, r.origin!!.src)
        assertEquals("→ arg0 de Cadena.usar", r.path.single().label)
    }

    @Test fun ftsCandidateWithoutSubstringDropped() {
        val r = ValueOrigin.analyze("origen-77", hits(exit(1, 1, "origen 7731"), exit(2, 1, "x origen-7731")))
        assertEquals(1, r.total); assertEquals(2L, r.first!!.ts)
    }

    @Test fun argFirstMeansOutsideTrace() {
        val r = ValueOrigin.analyze("fx-origen-7731", hits(enter(1, 2, "fx-origen-7731"), exit(5, 1, "fx-origen-7731")))
        assertTrue(r.outsideTrace); assertEquals("→ arg0 de Cadena.a", r.first!!.label)
        assertNull(r.origin)  // un retorno posterior no es el origen
        assertEquals("← retorno de Origen.token", r.firstCandidate!!.label)
    }

    @Test fun noMatchesIsEmpty() {
        val r = ValueOrigin.analyze("zzz", hits(exit(1, 1, "abc")))
        assertNull(r.first); assertNull(r.origin); assertFalse(r.outsideTrace); assertEquals(0, r.total)
    }

    @Test fun consecutiveRepeatsFolded() {
        val r = ValueOrigin.analyze(
            "fx-1234",
            hits(exit(1, 1, "fx-1234"), enter(2, 2, "fx-1234"), enter(3, 2, "fx-1234"), enter(4, 2, "fx-1234"), enter(5, 3, "fx-1234")),
        )
        assertEquals(listOf("→ arg0 de Cadena.a ×3", "→ arg0 de Cadena.b"), r.path.map { it.label })
    }

    @Test fun caseInsensitiveOption() {
        val h = hits(exit(1, 1, "FX-Origen-7731"))
        assertEquals(0, ValueOrigin.analyze("fx-origen-7731", h).total)
        assertEquals(1, ValueOrigin.analyze("fx-origen-7731", h, caseSensitive = false).total)
    }

    @Test fun pathIsCappedAndFlagged() {
        val many = hits(*Array(50) { enter(it + 1L, 2L + it % 2, "valor-xyz") })
        val r = ValueOrigin.analyze("valor-xyz", many, limit = 10)
        assertEquals(10, r.path.size); assertTrue(r.truncated); assertEquals(50, r.total)
    }

    @Test fun captureRetPathCanBeOrigin() {
        val cap = ValueHit(5, 3, 7, 255, 1, "captura ret.valor", "tk-7f3a")
        val tr = hits(exit(9, 1, "tk-7f3a"))
        val r = ValueOrigin.analyze("tk-7f3a", tr + cap)
        assertEquals(3, r.origin!!.src); assertEquals(listOf(0), r.path.map { it.src })
    }

    @Test fun ftsQueryEscapesQuotes() {
        assertEquals("\"fx origen 7731*\"", ValueOrigin.ftsQuery("fx-origen-7731"))
        assertEquals("\"a b*\"", ValueOrigin.ftsQuery("a\"b"))
        assertEquals("", ValueOrigin.ftsQuery("--- "))
    }

    @Test fun hitsAreVerifiedAndTrimmedAroundTheMatch() {
        val big = "x".repeat(5000) + "fx-origen-7731" + "y".repeat(5000)
        val h = ValueOrigin.hitsFromEvent(1, exit(1, 1, big), nm, "fx-origen-7731")
        assertEquals(1, h.size); assertTrue(h[0].value.length <= ValueOrigin.WINDOW + 20); assertTrue(h[0].value.contains("fx-origen-7731"))
        assertEquals(0, ValueOrigin.hitsFromEvent(1, exit(1, 1, "nada"), nm, "fx-origen-7731").size)
    }

    @Test fun networkHooksDoNotBeatTheExchange() {
        val x = HttpExchange(1, "GET", "https://h/token", 200, emptyList(), emptyList(), ByteArray(0), "tok fx-red-5521".toByteArray(), 1, 50, false)
        val read = AgentMessage.Hook(10, 1, 1, 1, 1, listOf(WireValue.Bytes("tok fx-red-5521".toByteArray(), false, 15)))
        val def = AgentMessage.HookDef(1, "net", "tls.read")
        assertEquals(emptyList<ValueHit>(), ValueOrigin.hitsFromHook(1, read, def))
        val r = ValueOrigin.analyze("fx-red-5521", ValueOrigin.hitsFromHook(1, read, def) + ValueOrigin.hitsFromExchange(2, x))
        assertEquals(2, r.origin!!.src)
        assertEquals(1, ValueOrigin.hitsFromHook(1, read, def, skipNet = false).size)
    }
}
