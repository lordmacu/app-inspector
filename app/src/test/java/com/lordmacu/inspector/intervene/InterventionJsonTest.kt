package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.store.InterventionStore
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.IvFrameInfo
import com.lordmacu.inspector.wire.IvLocal
import com.lordmacu.inspector.wire.WireValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InterventionJsonTest {
    private val park = ParkState(
        3, 1, 9, "main", 0, 100L, 3000,
        listOf(IvFrameInfo("Lcom/x/A;", "tick", "()V", 0, 21)),
        listOf(IvLocal("n", "I", 1, 0, WireValue.IntV(7)), IvLocal("s", "Ljava/lang/String;", 2, 55, WireValue.Str("hola", false))), 0, receivedMs = 1000L,
    )

    @Test fun stateShape() {
        val s = IvState(
            allowed = true, caps = 4,
            breakpoints = mapOf(1 to BreakpointSpec("Lcom/x/A;", "tick", "()V", -1, true, true, 3000, "")),
            rules = mapOf(2 to ValueRuleSpec("Lcom/x/C;", "doble", "(I)I", 0, 0, InputValue.I(99))),
            netRules = mapOf(3 to NetRuleSpec("", "*/config", 200, listOf("A" to "b"), "xy".toByteArray())),
            parked = mapOf(3 to park),
        )
        val j = JSONObject(InterventionJson.state(s, 1500L))
        assertTrue(j.getBoolean("allowed"))
        assertEquals("com.x.A", j.getJSONArray("breakpoints").getJSONObject(0).getString("class"))
        assertEquals(3000, j.getJSONArray("breakpoints").getJSONObject(0).getInt("timeoutMs"))
        assertEquals("return", j.getJSONArray("rules").getJSONObject(0).getString("kind"))
        assertEquals(99, j.getJSONArray("rules").getJSONObject(0).getInt("value"))
        val n = j.getJSONArray("netRules").getJSONObject(0)
        assertEquals("*", n.getString("method")); assertEquals(2, n.getInt("bodyBytes"))
        assertEquals(1, j.getJSONArray("parked").length())
    }

    @Test fun parkedLocalsAsJson() {
        val j = JSONObject(InterventionJson.parkedOne(park, 1500L))
        assertEquals("main", j.getString("thread"))
        assertEquals("com.x.A.tick", j.getString("method"))
        assertEquals(21, j.getInt("line"))
        assertEquals(2500, j.getInt("remainingMs")) // 3000 - (1500 - 1000)
        val l = j.getJSONArray("locals")
        assertEquals(7, l.getJSONObject(0).getInt("value"))
        assertEquals("hola", l.getJSONObject(1).getString("value"))
        assertEquals(55, l.getJSONObject(1).getLong("handle"))
        assertEquals(0L, JSONObject(InterventionJson.parkedOne(park, 99_999L)).getLong("remainingMs"))
    }

    @Test fun holdRenewsRemainingButNotPastHardCap() {
        val held = park.copy(renewedMs = 1400L)   // park.receivedMs = 1000, timeout 3000
        assertEquals(2900, JSONObject(InterventionJson.parkedOne(held, 1500L)).getInt("remainingMs"))
        // tope duro: 300 s desde que llego
        assertEquals(1000, JSONObject(InterventionJson.parkedOne(held.copy(renewedMs = 299_500L), 300_000L)).getInt("remainingMs"))
    }

    @Test fun logRows() {
        val j = JSONObject(
            InterventionJson.log(5, listOf(IvLogRow(7, 10, 1, 0, 2, 0, "doble=99"), IvLogRow(8, 11, 0, InterventionStore.LOG_UNDO_ALL, 0, 0, "deshacer todo"))),
        )
        assertEquals(2, j.getJSONArray("log").length())
        assertEquals("doble=99", j.getJSONArray("log").getJSONObject(0).getString("detail"))
        assertEquals(8, j.getLong("next"))
        assertEquals(0L, JSONObject(InterventionJson.log(5, emptyList())).getLong("next"))
    }

    @Test fun valueGrammar() {
        assertEquals(InputValue.I(99), InterventionJson.parseValue("99"))
        assertEquals(InputValue.J(9999999999), InterventionJson.parseValue("9999999999"))
        assertEquals(InputValue.D(1.5), InterventionJson.parseValue("1.5"))
        assertEquals(InputValue.Z(true), InterventionJson.parseValue("true"))
        assertEquals(InputValue.Str("a\"b"), InterventionJson.parseValue("\"a\\\"b\""))
        assertEquals(InputValue.Handle(12), InterventionJson.parseValue("\"#12\""))
        try { InterventionJson.parseValue("hola"); fail() } catch (_: IllegalArgumentException) { }
    }
}
