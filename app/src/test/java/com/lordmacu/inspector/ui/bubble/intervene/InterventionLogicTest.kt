package com.lordmacu.inspector.ui.bubble.intervene

import com.lordmacu.inspector.intervene.BreakpointSpec
import com.lordmacu.inspector.intervene.InterventionException
import com.lordmacu.inspector.intervene.IvState
import com.lordmacu.inspector.intervene.NetRuleSpec
import com.lordmacu.inspector.intervene.ParkState
import com.lordmacu.inspector.intervene.ValueRuleSpec
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.IvFrameInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InterventionLogicTest {
    private val names = NameResolver.Raw
    private fun park(tid: Int = 1, name: String = "main", timeout: Int = 20_000, received: Long = 1_000) = ParkState(
        1, 3, tid, name, 0, 0, timeout, listOf(IvFrameInfo("Lcom/x/Calculo;", "doble", "(I)I", 0, 12)), emptyList(), 0, received,
    )
    private val rule = ValueRuleSpec("Lcom/x/Calculo;", "doble", "(I)I", 0, 0, InputValue.I(99))

    @Test fun bannerCountdown() {
        assertEquals("En pausa: main en Calculo.doble (línea 12) — sigue sola en 17 s", bannerText(park(), names, 1_000 + 3_000))
        assertTrue(bannerText(park(), names, 1_000 + 25_000).endsWith("sigue sola en 0 s"))
        assertEquals("En pausa: hilo 7 en Calculo.doble (línea 12)", bannerText(park(tid = 7, name = "", timeout = 0), names, 5))
    }

    @Test fun indicatorNullWhenIdle() = assertNull(indicatorText(IvState()))

    @Test fun indicatorCountsAll() {
        val s = IvState(
            breakpoints = mapOf(2 to BreakpointSpec("La;", "m", "()V")), rules = mapOf(1 to rule),
            netRules = mapOf(3 to NetRuleSpec("", "*", 200, emptyList(), ByteArray(0))), parked = mapOf(1 to park()),
        )
        assertEquals("Intervención: 2 reglas · 1 punto · 1 en pausa", indicatorText(s))
        assertEquals("Intervención: 1 regla", indicatorText(IvState(rules = mapOf(1 to rule))))
    }

    @Test fun ruleRowWithHits() {
        assertEquals("#1 Calculo.doble → devolver 99 (12 veces)", ruleRow(1, rule, names, 12))
        assertEquals("#2 Calculo.doble → argumento 0 = \"x\" (1 vez) · si n > 3", ruleRow(2, rule.copy(action = 1, value = InputValue.Str("x"), cond = "n > 3"), names, 1))
    }

    @Test fun ivLogRowsPerKind() {
        fun row(kind: Int, detail: String, rule: Int = 4) = ivLogRow(IvLogRow(1, 0, 1, kind, rule, 0, detail), names).substringAfter(" · ")
        val d = "Lcom/x/Calculo;.doble(I)I → 99"
        assertEquals("devolvió 99 en Calculo.doble", row(0, d))
        assertEquals("cambió el argumento 0 a 5 en Calculo.doble", row(1, "Lcom/x/Calculo;.doble(I)I arg0 → 5"))
        assertEquals("cambió un local: marco 0 reg 3 = 5", row(2, "set-local marco 0 reg 3 = 5"))
        assertEquals("sirvió una respuesta modificada (regla #4)", row(3, "GET /config"))
        assertTrue(row(4, "").startsWith("bajó la conexión a HTTP/1.1"))
        assertTrue(row(5, "").startsWith("el hilo principal espera"))
        assertEquals("no se pausó: ya hay 4 hilos en pausa", row(6, "tope"))
        assertEquals("llamada externa: x", row(7, "x"))
        assertEquals("la regla #4 no se aplicó: conexión ambigua", row(8, "conexión ambigua"))
        assertEquals("forzó el retorno del marco 0: true", row(9, "true"))  // G2: kind propio, no colisiona con el 3
        assertEquals("devolvió un valor: raro", row(0, "raro"))
        assertTrue(Regex("""\d\d:\d\d:\d\d · .*""").matches(ivLogRow(IvLogRow(1, 1_000, 1, 0, 1, 0, d), names)))
    }

    @Test fun parseValueTextPerType() {
        assertEquals(InputValue.I(99), parseValueText("99", "I"))
        assertEquals(InputValue.J(-5), parseValueText(" -5 ", "J"))
        assertEquals(InputValue.Z(true), parseValueText("true", "Z"))
        assertEquals(InputValue.D(1.5), parseValueText("1.5", "D"))
        assertEquals(InputValue.C('a'), parseValueText("'a'", "C"))
        assertEquals(InputValue.Str("mundo"), parseValueText("\"mundo\"", "Ljava/lang/String;"))
        assertEquals(InputValue.Str("mundo"), parseValueText("\"mundo\"", "String"))
        assertEquals(InputValue.Null, parseValueText("null", "Ljava/lang/String;"))
        assertEquals(InputValue.Handle(12), parseValueText("#12", "Lcom/x/Foo;"))
        for ((t, ty) in listOf("abc" to "I", "300" to "B", "yes" to "Z", "null" to "I", "#0" to "Lx;", "\"a\"" to "Lcom/x/Foo;", "sin comillas" to "String")) {
            try { parseValueText(t, ty); fail("$t como $ty debía fallar") } catch (e: InterventionException) { assertNotNull(e.message) }
        }
        try { parseValueText("abc", "I"); fail() } catch (e: InterventionException) { assertEquals("«abc» no es un entero (int)", e.message) }
    }

    @Test fun anrWarningOnlyOnMain() {
        assertNotNull(mainAnrWarning(park(tid = 4242), pid = 4242))
        assertNull(mainAnrWarning(park(tid = 4243, name = "worker"), pid = 4242))
        assertNotNull(mainAnrWarning(park(name = "main")))
        assertNull(mainAnrWarning(park(name = "OkHttp")))
    }

    @Test fun hitsAndBreakpointRows() {
        val rows = listOf(IvLogRow(1, 0, 1, 0, 1, 0, ""), IvLogRow(2, 0, 1, 3, 1, 0, ""), IvLogRow(3, 0, 1, 8, 1, 0, ""), IvLogRow(4, 0, 1, 1, 2, 0, ""), IvLogRow(5, 0, 1, 9, 1, 0, ""))
        assertEquals(mapOf(1 to 2, 2 to 1), hitCounts(rows))  // el force-return (kind 9, bpId 1) NO cuenta como hit de regla
        val b = BreakpointSpec("Lcom/x/Principal;", "tick", "(I)V", once = true, timeoutMs = 20_000, cond = "n > 3")
        assertEquals("#3 Principal.tick · si n > 3 · una vez · máx 20 s · pendiente: la clase o el método aún no están cargados", bpRow(3, b, names, true))
        assertEquals("#5 GET /config* → 200 (0 veces)", netRuleRow(5, NetRuleSpec("GET", "/config*", 200, emptyList(), ByteArray(0)), 0))
    }

    @Test fun sigPartsAndTypes() {
        assertEquals(listOf("I", "[Ljava/lang/String;", "J") to "V", sigParts("(I[Ljava/lang/String;J)V"))
        assertEquals(emptyList<String>() to "I", sigParts("()I"))
        assertNull(sigParts("I")); assertNull(sigParts("(Lx"))
        assertEquals("J", inferType("99999999999")); assertEquals("Ljava/lang/String;", inferType("\"a\""))
        assertNull(valueError("", "I")); assertNull(valueError("5", null)); assertNotNull(valueError("x", "I"))
    }
}
