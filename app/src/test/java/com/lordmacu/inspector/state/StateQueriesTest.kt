package com.lordmacu.inspector.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StateQueriesTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var n = 0
    private fun s(v: String) = WireValue.Str(v, false)
    private fun hook(id: Long, obj: Long, phase: Int, value: String, grouped: Int = 0, field: String = "a", writer: String = "x.W.m") =
        Hook(id, 1, 0x7000, phase, obj, listOf(s(value), s(field), WireValue.Null, s(writer), WireValue.IntV(grouped)))

    private fun setup(name: String = "La/b;.a", hooks: List<Hook>): Pair<SessionStore, Long> {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 60_000)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", name)) + hooks)
        return st to id
    }

    private fun q(x: String) = com.lordmacu.inspector.util.Json.quote("\"$x\"")

    private fun rows(json: String) = Regex("\"seq\":(\\d+).*?\"prev\":(null|\"(?:[^\"\\\\]|\\\\.)*\")").findAll(json).map { it.groupValues[2] }.toList()

    /** I2: el `ts` del agente es CLOCK_MONOTONIC en ns; la consulta lo da en ms de pared (mismo ancla que las capturas). */
    @Test fun timesAreWallClockMillis() {
        val mono = System.nanoTime() - 5_000_000_000L  // hace 5 s
        val h = Hook(mono, 1, 0x7000, 1, 1, listOf(s("v"), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val (st, id) = setup(hooks = listOf(h))
        val now = System.currentTimeMillis()
        // Solo comprueba que ts son ms de pared cerca de ahora (no ns monótonos): ventana amplia para no romperse con la máquina cargada.
        fun near(t: Long) = assertTrue("$t vs $now", t in now - 120_000..now + 5_000)
        near(org.json.JSONObject(StateQueries.currentJson(st, id, null, bootWallMs = 0)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects").getJSONObject(0).getLong("lastTs"))
        near(org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10, bootWallMs = 0)).getJSONArray("rows").getJSONObject(0).getLong("ts"))
        val sj = org.json.JSONObject(StateQueries.searchJson(st, id, null, "v", false, 10, bootWallMs = 0))
        near(sj.getJSONArray("matches").getJSONObject(0).getLong("ts")); near(sj.getJSONArray("first").getJSONObject(0).getLong("ts"))
    }

    @Test fun historyReconstructsPreviousPerObjectAndField() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "a1"), hook(2, 2, 1, "b1"), hook(3, 1, 1, "a2"), hook(4, 2, 1, "b2")))
        assertEquals(listOf("null", "null", q("a1"), q("b1")), rows(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10)))
    }

    @Test fun currentSumsGroupedChangesAndKeepsLastValue() {
        fun num(seq: Long, v: Int, g: Int) = Hook(seq, 1, 0x7000, 1, 1, listOf(WireValue.IntV(v), s("a"), WireValue.Null, s("w"), WireValue.IntV(g)))
        val hs = (1..50).map { num(it.toLong(), it, 0) } + num(51, 10000, 9949)
        val (st, id) = setup(hooks = hs)
        val j = StateQueries.currentJson(st, id, null)
        assertTrue(j, j.contains("\"changes\":10000") && j.contains("\"value\":\"10000\""))
    }

    @Test fun initialEventIsPreviousButNotAChange() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 0, "a"), hook(2, 1, 1, "b")))
        assertEquals(q("a"), rows(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10))[1])
        assertTrue(StateQueries.currentJson(st, id, null).contains("\"changes\":1"))
    }

    private fun container(id: Long, hookId: Int, obj: Long, v: Int, grouped: Int = 0) =
        Hook(id, 1, hookId, 1, obj, listOf(WireValue.IntV(v), WireValue.Obj("Lkotlinx/coroutines/flow/StateFlowImpl;", 0), s("a.B.c"), WireValue.IntV(grouped)))

    @Test fun presetEventsUseLineNameAndOwner() {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(HookDef(0x4000, "state", "state.flow"), container(1, 0x4000, 1, 3)))
        val j = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches").getJSONObject(0)
        assertEquals("state.flow", j.getString("id"))
        val o = j.getJSONArray("objects").getJSONObject(0)
        assertTrue(o.getString("owner"), o.getString("owner").contains("StateFlowImpl")); assertTrue(o.isNull("field")); assertEquals("3", o.getString("value"))
    }

    @Test fun listRowShowsSizeAndTheListObject() {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        fun sub(seq: Long, size: WireValue) = Hook(seq, 1, 0x4000, 1, 7, listOf(WireValue.Obj("Ljava/util/ArrayList;", 0xabc), WireValue.Obj("Landroidx/recyclerview/widget/ListAdapter;", 1), size, s("a.B.c"), WireValue.IntV(0)))
        st.appendBatch(id, listOf(HookDef(0x4000, "state", "state.list"), sub(1, WireValue.IntV(3)), sub(2, WireValue.IntV(5))))
        val o = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects").getJSONObject(0)
        assertEquals("List(size=5) java.util.ArrayList@abc", o.getString("value")); assertEquals(2, o.getInt("changes"))
        // tamaño ilegible (lista inmutable sin campo size): solo el objeto
        st.appendBatch(id, listOf(sub(3, WireValue.Unreadable)))
        val o2 = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects").getJSONObject(0)
        assertEquals("java.util.ArrayList@abc", o2.getString("value"))
    }

    @Test fun containerChangesSumAcrossHookIdsOfOneName() {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(HookDef(0x4000, "state", "state.flow"), HookDef(0x4001, "state", "state.flow"),
            container(1, 0x4000, 1, 1), container(2, 0x4001, 1, 2), container(3, 0x4000, 1, 3, grouped = 4), container(4, 0x4001, 2, 9)))
        val ws = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches")
        assertEquals(1, ws.length())
        val objs = ws.getJSONObject(0).getJSONArray("objects")
        assertEquals(2, objs.length())
        assertEquals(7, objs.getJSONObject(0).getInt("changes")); assertEquals("3", objs.getJSONObject(0).getString("value"))
        assertEquals(1, objs.getJSONObject(1).getInt("changes"))
        val rows = org.json.JSONObject(StateQueries.historyJson(st, id, null, "state.flow", 1, 0, 10)).getJSONArray("rows")
        assertEquals(3, rows.length())
        assertEquals("1", rows.getJSONObject(1).getString("prev")); assertEquals("2", rows.getJSONObject(2).getString("prev"))
    }

    private fun seqs(json: String) = Regex("\"seq\":([0-9]+)").findAll(json).map { it.groupValues[1].toLong() }.toList()

    @Test fun historyShowsRealNamesWithMapping() {
        val d = deob("com.x.Sesion -> a.b:\n    java.lang.String token -> a\n    void ok() -> c\n")
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "t", writer = "a.b.c")))
        assertEquals("com.x.Sesion.token", StateQueries.watchId(HookDef(1, "state", "La/b;.a"), d))
        val j = StateQueries.historyJson(st, id, d, "com.x.Sesion.token", null, 0, 10)
        assertTrue(j, j.contains("\"field\":\"token\"") && j.contains("com.x.Sesion.ok"))
    }

    @Test fun historyPagesAfterSeqWithPrevFromEarlierRows() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "v1"), hook(2, 1, 1, "v2"), hook(3, 1, 1, "v3")))
        val all = seqs(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10))
        val j = StateQueries.historyJson(st, id, null, "a.b.a", null, all[1], 10)
        assertEquals(listOf(q("v2")), rows(j))
    }

    @Test fun currentIsExactNewestValueEvenWhenDeadlineCutsTheScan() {
        fun num(seq: Long, v: Int) = Hook(seq, 1, 0x7000, 1, 1, listOf(WireValue.IntV(v), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val (st, id) = setup(hooks = (1..1000).map { num(it.toLong(), it) })
        val j = StateQueries.currentJson(st, id, null, deadlineMs = 0, page = 10)
        assertTrue(j, j.contains("\"value\":\"1000\"") && j.contains("\"truncated\":true"))
        assertTrue(j, j.contains("\"changes\":10}") || j.contains("\"changes\":10,"))
    }

    /** I5: con la pestaña abierta cada poll pide `current`; tras la primera, solo se leen las filas nuevas (y el valor sigue exacto). */
    @Test fun currentReadsOnlyNewRowsOnLaterCalls() {
        fun num(seq: Long, v: Int) = Hook(seq, 1, 0x7000, 1, 1, listOf(WireValue.IntV(v), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val (st, id) = setup(hooks = (1..300).map { num(it.toLong(), it) })
        StateQueries.currentJson(st, id, null)
        val r0 = StateQueries.rowsRead
        st.appendBatch(id, listOf(num(301, 301), num(302, 302)))
        val j = StateQueries.currentJson(st, id, null)
        assertEquals(2L, StateQueries.rowsRead - r0)
        assertTrue(j, j.contains("\"value\":\"302\"") && j.contains("\"changes\":302") && j.contains("\"truncated\":false"))
        StateQueries.currentJson(st, id, null)
        assertEquals(2L, StateQueries.rowsRead - r0)
    }

    /** I5: una primera pasada cortada por el plazo se completa en las llamadas siguientes: `changes` deja de ser cota inferior. */
    @Test fun currentBackfillsACutScanOnLaterCalls() {
        fun num(seq: Long, v: Int) = Hook(seq, 1, 0x7000, 1, 1, listOf(WireValue.IntV(v), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val (st, id) = setup(hooks = (1..1000).map { num(it.toLong(), it) })
        assertTrue(StateQueries.currentJson(st, id, null, deadlineMs = 0, page = 10).contains("\"truncated\":true"))
        st.appendBatch(id, listOf(num(1001, 1001)))
        val j = StateQueries.currentJson(st, id, null)
        assertTrue(j, j.contains("\"value\":\"1001\"") && j.contains("\"changes\":1001") && j.contains("\"truncated\":false"))
    }

    /** I5/T10: `state list` pregunta en una sola consulta qué vigilancias tienen eventos. */
    @Test fun hookIdsWithEventsListsOnlyDefsThatHaveRows() {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", "La/b;.a"), HookDef(0x7001, "state", "La/b;.c"), HookDef(0x10, "screen", "x"), hook(1, 1, 1, "v")))
        assertEquals(setOf(0x7000), st.hookIdsWithEvents(id, "state"))
    }

    @Test fun historyAdvancesAcrossPagesWithPrevAcrossBoundaries() {
        val (st, id) = setup(hooks = (1..30).map { hook(it.toLong(), 1, 1, "v$it") })
        val seen = ArrayList<Long>(); val prevs = ArrayList<String>(); var after = 0L
        repeat(20) {
            val j = StateQueries.historyJson(st, id, null, "a.b.a", null, after, 7, page = 3)
            val s7 = seqs(j); if (s7.isEmpty()) return@repeat
            seen += s7; prevs += rows(j)
            after = Regex("\"next\":([0-9]+)").find(j)!!.groupValues[1].toLong()
        }
        assertEquals(30, seen.size); assertEquals(seen.sorted(), seen)
        assertEquals("null", prevs[0]); assertEquals(q("v7"), prevs[7]); assertEquals(q("v14"), prevs[14])
        val last = StateQueries.historyJson(st, id, null, "a.b.a", null, seen[22], 7, page = 3)
        assertTrue(last, last.contains("\"truncated\":false"))
    }

    @Test fun historyTruncatedOnlyWhenMoreRowsAndStalledScanStillAdvances() {
        val (st, id) = setup(hooks = (1..10).map { hook(it.toLong(), 1, 1, "v$it") })
        val full = StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10)
        assertTrue(full, full.contains("\"truncated\":false"))
        val cut = StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 100, deadlineMs = 0, page = 3)
        assertTrue(cut, cut.contains("\"truncated\":true") && !cut.contains("\"next\":0,"))
    }

    private fun wheres(j: String) = Regex("\"where\":\"(\\w+)\"").findAll(j).map { it.groupValues[1] }.toList()

    @Test fun searchFindsInNewPrevAndNamesWithFirstPerWatch() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "x"), hook(2, 1, 1, "y"), hook(3, 1, 1, "hit"), hook(5, 1, 1, "z")))
        val j = StateQueries.searchJson(st, id, null, "hit", false, 10)
        assertEquals(j, listOf(3L, 4L), seqs(j.substringBefore("\"first\"")))
        assertEquals(j, listOf("nuevo", "anterior"), wheres(j.substringBefore("\"first\"")))
        assertEquals(j, listOf(3L), seqs(j.substringAfter("\"first\"").substringBefore("\"total\"")))
        assertTrue(j, j.contains("\"total\":2") && j.contains("\"truncated\":false"))
    }

    @Test fun searchCaseInsensitive() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "tok-1")))
        assertTrue(StateQueries.searchJson(st, id, null, "TOK", true, 10).contains("\"total\":1"))
        assertTrue(StateQueries.searchJson(st, id, null, "TOK", false, 10).contains("\"total\":0"))
    }

    @Test fun searchMatchesRealFieldAndWriterNames() {
        val d = deob("com.x.Sesion -> a.b:\n    java.lang.String token -> a\n    void ok() -> c\n")
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "v", writer = "a.b.c")))
        assertEquals(listOf("nombre"), wheres(StateQueries.searchJson(st, id, d, "token", false, 10)))
        assertEquals(listOf("nombre"), wheres(StateQueries.searchJson(st, id, d, "Sesion.ok", false, 10)))
    }

    @Test fun searchLimitAndTotal() {
        val (st, id) = setup(hooks = (1..5).map { hook(it.toLong(), 1, 1, "m$it") })
        val j = StateQueries.searchJson(st, id, null, "m", false, 2)
        assertEquals(j, listOf(1L, 2L), seqs(j.substringBefore("\"first\"")))
        // más coincidencias que limit: el tramo acaba en la última devuelta (total del tramo; sumable entre llamadas)
        assertTrue(j, j.contains("\"total\":2") && j.contains("\"truncated\":true") && scannedTo(j) == 2L)
        val j2 = StateQueries.searchJson(st, id, null, "m", false, 2, after = scannedTo(j))
        assertEquals(j2, listOf(3L, 4L), seqs(j2.substringBefore("\"first\"")))
        val j3 = StateQueries.searchJson(st, id, null, "m", false, 2, after = scannedTo(j2))
        assertEquals(j3, listOf(5L), seqs(j3.substringBefore("\"first\"")))
        assertTrue(j3, j3.contains("\"truncated\":false") && j3.contains("\"total\":1"))
    }

    @Test fun searchDeadlineSetsTruncated() {
        val (st, id) = setup(hooks = (1..30).map { hook(it.toLong(), 1, 1, "m$it") })
        assertTrue(StateQueries.searchJson(st, id, null, "m", false, 5, deadlineMs = 0, page = 10).contains("\"truncated\":true"))
    }

    private fun scannedTo(j: String) = Regex("\"scannedTo\":([0-9]+)").find(j)!!.groupValues[1].toLong()

    @Test fun searchTruncatedReportsScannedToAndResumesWithAfter() {
        val (st, id) = setup(hooks = (1..30).map { hook(it.toLong(), 1, 1, "v$it") })
        val cut = StateQueries.searchJson(st, id, null, "v30", false, 5, deadlineMs = 0, page = 10)
        assertTrue(cut, cut.contains("\"truncated\":true") && scannedTo(cut) == 10L && cut.contains("\"total\":0"))
        val rest = StateQueries.searchJson(st, id, null, "v30", false, 5, after = scannedTo(cut))
        assertTrue(rest, rest.contains("\"total\":1") && rest.contains("\"prev\":\"\\\"v29\\\"\""))
    }

    /** Codex #1: entre el valor y su cambio, más de 50 000 eventos de otro gancho; al reanudar, el anterior sigue saliendo. */
    @Test fun resumedSearchFindsThePreviousValueFarBehindOtherHooks() {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 60_000)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", "La/b;.a"), HookDef(0x10, "net", "red"), hook(1, 1, 1, "viejo"), hook(2, 2, 1, "otro")))
        repeat(6) { st.appendBatch(id, List(10_000) { Hook(3, 1, 0x10, 1, 0, listOf(s("x"))) }) }
        st.appendBatch(id, listOf(hook(4, 1, 1, "nuevo")))
        val j = StateQueries.searchJson(st, id, null, "nuevo", false, 5, after = 2)
        assertTrue(j, j.contains("\"total\":1") && j.contains("\"prev\":\"\\\"viejo\\\"\""))
    }

    @Test fun searchPrevStaysExactForEvictedKey() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "zz"), hook(2, 2, 1, "bb"), hook(3, 1, 1, "qq"), hook(4, 2, 1, "cc")))
        val j = StateQueries.searchJson(st, id, null, "zz", false, 5, seenCap = 1)
        assertTrue(j, j.contains("\"where\":\"anterior\"") && j.contains("\"prev\":\"\\\"zz\\\"\""))
    }

    @Test fun searchMatchesTextInsideNativeBytes() {
        val (st, id) = nativeStore(nat(1, "xabcx".toByteArray()))
        val j = StateQueries.searchJson(st, id, null, "abc", false, 5)
        assertTrue(j, j.contains("\"total\":1") && j.contains("\"where\":\"nuevo\""))
    }

    @Test fun searchMatchesTextInsideTheNativePreviousValue() {
        val (st, id) = nativeStore(nat(1, "xabcx".toByteArray()), nat(2, "zzzzz".toByteArray()))
        val j = StateQueries.searchJson(st, id, null, "abc", false, 5)
        assertTrue(j, j.contains("\"total\":2") && j.contains("\"where\":\"anterior\""))
    }

    @Test fun byteRunsMergesCloseChangesAndKeepsFarApart() {
        val old = ByteArray(48); val new = old.copyOf(); new[1] = 1; new[3] = 2; new[40] = 9
        assertEquals(listOf(StateQueries.ByteRun(1, "000000", "010002"), StateQueries.ByteRun(40, "00", "09")), StateQueries.byteRuns(old, new))
        assertTrue(StateQueries.byteRuns(null, new).isEmpty())
    }

    @Test fun historyNativeRowsCarryDiff() {
        fun nh(seq: Long, ph: Int, b: ByteArray) = Hook(seq, 1, 0x7100, ph, 0, listOf(WireValue.Bytes(b, false, b.size.toLong()), s("lib.so+0x10"), s("lib.so+0x44"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(HookDef(0x7100, "state", "libx.so+0x10"), nh(1, 0, byteArrayOf(1, 2, 3, 4)), nh(2, 1, byteArrayOf(1, 9, 3, 4))))
        val j = StateQueries.historyJson(st, id, null, "libx.so+0x10", null, 0, 10)
        assertTrue(j, j.contains("\"diff\":[{\"off\":1,\"old\":\"02\",\"new\":\"09\"}]"))
        assertTrue(j, j.contains("\"diff\":[]"))
    }

    /** I4: la misma ubicación vigilada con otro largo es otra vigilancia (otro hookId): no se mezclan valor, cambios ni "anterior". */
    @Test fun nativeWatchesOfOneLocationKeyByHookId() {
        fun nh(seq: Long, hookId: Int, b: ByteArray) = Hook(seq, 1, hookId, 1, 0x1000, listOf(WireValue.Bytes(b, false, b.size.toLong()), s("libx.so+0x10"), s("w"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(HookDef(0x7100, "state", "libx.so+0x10"), HookDef(0x7101, "state", "libx.so+0x10"),
            nh(1, 0x7100, byteArrayOf(1)), nh(2, 0x7101, byteArrayOf(2, 2)), nh(3, 0x7100, byteArrayOf(3)), nh(4, 0x7101, byteArrayOf(4, 4))))
        // `current`: la definición vieja (0x7100) está dada de baja; solo la más nueva es la actual, sin id repetido.
        val ws = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches")
        assertEquals(1, ws.length())
        assertEquals(0x7101, ws.getJSONObject(0).getInt("hookId"))
        val o = ws.getJSONObject(0).getJSONArray("objects").getJSONObject(0)
        assertEquals("0404", o.getString("value")); assertEquals(2, o.getInt("changes"))
        val rows = org.json.JSONObject(StateQueries.historyJson(st, id, null, "libx.so+0x10", null, 0, 10)).getJSONArray("rows")
        assertEquals(listOf("null", "null", "01", "0202"), (0 until rows.length()).map { rows.getJSONObject(it).opt("prev").toString() })
    }

    @Test fun nativeWriterKeepsAgentTextWithoutRetrace() {
        val h = Hook(1, 1, 0x7100, 1, 0, listOf(WireValue.Bytes(byteArrayOf(1, 2, 3, 4), false, 4), s("lib.so+0x10"), s("libx.so+0x1774"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(HookDef(0x7100, "state", "libx.so+0x10"), h))
        val j = StateQueries.historyJson(st, id, null, "libx.so+0x10", null, 0, 10)
        assertTrue(j, j.contains("\"writer\":\"libx.so+0x1774\""))
        val c = StateQueries.currentJson(st, id, null)
        assertTrue(c, c.contains("\"writer\":\"libx.so+0x1774\""))
    }

    private fun nat(seq: Long, b: ByteArray, hookId: Int = 0x7100, ph: Int = 1) =
        Hook(seq, 1, hookId, ph, 0x1000, listOf(WireValue.Bytes(b, false, b.size.toLong()), s("libx.so+0x10"), s("w"), WireValue.IntV(0)))

    private fun nativeStore(vararg hs: Hook): Pair<SessionStore, Long> {
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 60_000)
        st.appendBatch(id, listOf(HookDef(0x7100, "state", "libx.so+0x10")) + hs)
        return st to id
    }

    @Test fun hexOfLargeValueIsLowercaseAndTruncatedAt4096Bytes() {
        val b = ByteArray(5000) { (it and 0xff).toByte() }; b[0] = 0xAB.toByte()
        val (st, id) = nativeStore(nat(1, b))
        val v = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects").getJSONObject(0).getString("value")
        assertTrue(v.startsWith("ab0102")); assertEquals(4096 * 2 + 1, v.length); assertTrue(v.endsWith("…"))
    }

    @Test fun searchNativeUsesFullValueAndByteAlignment() {
        val b = ByteArray(5000); "needle".toByteArray().copyInto(b, 4500)  // pasado el recorte de 4096 bytes
        val (st, id) = nativeStore(nat(1, b), nat(2, byteArrayOf(0x1a, 0x2b)))
        assertTrue(StateQueries.searchJson(st, id, null, "needle", false, 5).contains("\"total\":1"))
        // "a2" aparece en el hex "1a2b" desalineado (nibbles): no cuenta; "1a" sí (alineado)
        assertTrue(StateQueries.searchJson(st, id, null, "a2", false, 5).contains("\"total\":0"))
        assertTrue(StateQueries.searchJson(st, id, null, "1a", false, 5).contains("\"total\":1"))
    }

    @Test fun nativeIsByHookIdRangeNotByValueType() {
        // fila de campo con valor Bytes: sin diff ni escritor intacto; fila nativa: con diff
        val f = Hook(1, 1, 0x7000, 1, 1, listOf(WireValue.Bytes(byteArrayOf(1), false, 1), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val (st, id) = setup(hooks = listOf(f))
        assertTrue(!StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10).contains("\"diff\""))
    }

    @Test fun historyCutDistinguishesLimitFromTimeAndZeroLimitGivesNoRows() {
        val (st, id) = setup(hooks = (1..10).map { hook(it.toLong(), 1, 1, "v$it") })
        val lim = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 3))
        assertTrue(lim.getBoolean("truncated")); assertEquals("limite", lim.getString("cut")); assertEquals(3, lim.getJSONArray("rows").length())
        val time = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 100, deadlineMs = 0, page = 3))
        assertTrue(time.getBoolean("truncated")); assertEquals("tiempo", time.getString("cut"))
        val all = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10))
        assertTrue(!all.getBoolean("truncated")); assertTrue(all.isNull("cut"))
        val zero = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 0))
        assertEquals(0, zero.getJSONArray("rows").length()); assertEquals(0L, zero.getLong("next"))
    }

    /** El plazo vence justo tras la última página: no hay más filas, así que no es `truncated`. */
    @Test fun historyDeadlineAfterLastPageIsNotTruncated() {
        val (st, id) = setup(hooks = (1..3).map { hook(it.toLong(), 1, 1, "v$it") })
        val j = StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 100, deadlineMs = 0, page = 3)
        assertTrue(j, j.contains("\"truncated\":false"))
    }

    @Test fun currentGroupsByWatchObjectAndFieldNotOwner() {
        fun c(seq: Long, owner: String, v: Int) = Hook(seq, 1, 0x4000, 1, 1, listOf(WireValue.IntV(v), WireValue.Obj(owner, 0), s("a.B.c"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 60_000)
        st.appendBatch(id, listOf(HookDef(0x4000, "state", "state.flow"), c(1, "La/A;", 1), c(2, "La/B;", 2)))
        val objs = org.json.JSONObject(StateQueries.currentJson(st, id, null)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects")
        assertEquals(1, objs.length()); assertEquals(2, objs.getJSONObject(0).getInt("changes"))
    }

    /** Sesión anterior al arranque del dispositivo: su `ts` no cabe en el reloj actual, sale null (el panel pinta "—"). */
    @Test fun timesAreNullForSessionsBeforeDeviceBoot() {
        val h = Hook(System.nanoTime() - 1_000_000_000L, 1, 0x7000, 1, 1, listOf(s("v"), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 3_600_000)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", "La/b;.a"), h))
        val boot = System.currentTimeMillis() - 10_000  // el dispositivo arrancó mucho después de que empezó la sesión (hace 1 h)
        val cur = org.json.JSONObject(StateQueries.currentJson(st, id, null, bootWallMs = boot)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects").getJSONObject(0)
        assertTrue(cur.isNull("lastTs"))
        assertTrue(org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10, bootWallMs = boot)).getJSONArray("rows").getJSONObject(0).isNull("ts"))
        assertTrue(org.json.JSONObject(StateQueries.searchJson(st, id, null, "v", false, 10, bootWallMs = boot)).getJSONArray("matches").getJSONObject(0).isNull("ts"))
    }

    @Test fun currentCacheIsDroppedWhenTooBigOrPruned() {
        fun num(seq: Long, v: Int, obj: Long) = Hook(seq, 1, 0x7000, 1, obj, listOf(WireValue.IntV(v), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val (st, id) = setup(hooks = (1..20).map { num(it.toLong(), it, it.toLong()) })
        val old = StateQueries.maxAcc
        try {
            StateQueries.maxAcc = 5  // más filas de las que caben: no se guarda, cada llamada relee todo
            StateQueries.currentJson(st, id, null)
            val r0 = StateQueries.rowsRead
            StateQueries.currentJson(st, id, null)
            assertEquals(20L, StateQueries.rowsRead - r0)
        } finally { StateQueries.maxAcc = old }
        val (st2, id2) = setup(hooks = (1..5).map { num(it.toLong(), it, 1) })
        StateQueries.currentJson(st2, id2, null)
        st2.writableDatabase.execSQL("DELETE FROM hooks WHERE session_id=? AND seq=5", arrayOf<Any>(id2))
        val j = StateQueries.currentJson(st2, id2, null)
        assertTrue(j, j.contains("\"value\":\"4\"") && j.contains("\"changes\":4"))
    }

    private fun tsNull(startedAt: Long, boot: Long): Boolean {
        val h = Hook(System.nanoTime() - 1_000_000_000L, 1, 0x7000, 1, 1, listOf(s("v"), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, startedAt)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", "La/b;.a"), h))
        return org.json.JSONObject(StateQueries.currentJson(st, id, null, bootWallMs = boot)).getJSONArray("watches").getJSONObject(0).getJSONArray("objects").getJSONObject(0).isNull("lastTs")
    }

    /** Un salto de reloj de pared (NTP/manual) a mitad de sesión no debe anular los `ts` de una sesión de este arranque. */
    @Test fun wallClockJumpDoesNotNullTsOfThisBoot() {
        val boot = System.currentTimeMillis() - 100_000  // el salto adelantó 5 s la estimación del arranque
        assertTrue(!tsNull(boot - 4_000, boot))
        assertTrue(tsNull(boot - 3_600_000, boot))  // sesión de un arranque anterior
    }

    @Test fun searchHexLiteralMatchesFullBytesAlignedAndCaseInsensitive() {
        val b = ByteArray(5000); b[4500] = 0xAB.toByte(); b[4501] = 0xCD.toByte()
        val (st, id) = nativeStore(nat(1, b))
        assertTrue(StateQueries.searchJson(st, id, null, "ABCD", false, 5).contains("\"total\":1"))
        assertTrue(StateQueries.searchJson(st, id, null, "abcd", false, 5).contains("\"total\":1"))
        assertTrue(StateQueries.searchJson(st, id, null, "bcd0", false, 5).contains("\"total\":0"))
    }

    @Test fun historyTimeCutOnlyIfAMatchingRowRemains() {
        fun o(seq: Long, hookId: Int) = Hook(seq, 1, hookId, 1, 1, listOf(s("v$seq"), s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 60_000)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", "La/b;.a"), HookDef(0x7001, "state", "La/b;.z"), o(1, 0x7000), o(2, 0x7000), o(3, 0x7001), o(4, 0x7001)))
        val j = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 100, deadlineMs = 0, page = 2))
        assertTrue(!j.getBoolean("truncated")); assertTrue(j.isNull("cut"))
    }

    @Test fun valueChunkServesStoredValueByRange() {
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, "AAAAAAAAAA")))  // valor de 10 bytes
        val seq = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10)).getJSONArray("rows").getJSONObject(0).getLong("seq")
        val a = org.json.JSONObject(StateQueries.valueChunk(st, id, seq, 0, 4))
        assertEquals(10, a.getInt("total")); assertEquals("AAAA", a.getString("chunk"))
        assertEquals("text", a.getString("encoding")); assertTrue(a.getBoolean("more"))
        val b = org.json.JSONObject(StateQueries.valueChunk(st, id, seq, 8, 4))
        assertEquals(8, b.getInt("offset")); assertEquals(2, b.getInt("len")); assertEquals("AA", b.getString("chunk")); assertTrue(!b.getBoolean("more"))
        assertTrue(org.json.JSONObject(StateQueries.valueChunk(st, id, 9999, 0, 4)).has("error"))
    }

    @Test fun valueChunkKeepsFullValueOver4096AndServesAcrossBoundary() {
        val value = (0 until 5000).joinToString("") { ('a' + it % 26).toString() }  // 5000 bytes ASCII, > 4096
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, value)))
        val seq = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10)).getJSONArray("rows").getJSONObject(0).getLong("seq")
        // el store conserva el valor completo (sin recortar a 4096)
        val full = org.json.JSONObject(StateQueries.valueChunk(st, id, seq, 0, 16384))
        assertEquals(5000, full.getInt("total")); assertEquals(5000, full.getInt("len")); assertTrue(!full.getBoolean("more"))
        assertEquals(value, full.getString("chunk"))
        // un trozo que cruza el límite de 4096
        val mid = org.json.JSONObject(StateQueries.valueChunk(st, id, seq, 4090, 16))
        assertEquals(5000, mid.getInt("total")); assertEquals(4090, mid.getInt("offset")); assertEquals(16, mid.getInt("len"))
        assertEquals(value.substring(4090, 4106), mid.getString("chunk")); assertTrue(mid.getBoolean("more"))
    }

    /** M5: un acento o emoji en el borde de un trozo no sale como U+FFFD; el siguiente trozo lo trae entero. */
    @Test fun valueChunkTextNeverSplitsAUtf8Character() {
        val value = "abñ😀c€".repeat(50)
        val (st, id) = setup(hooks = listOf(hook(1, 1, 1, value)))
        val seq = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10)).getJSONArray("rows").getJSONObject(0).getLong("seq")
        for (limit in listOf(1, 2, 3, 4, 5, 7, 16)) {  // < 4: el trozo se alarga hasta completar el carácter
            val out = StringBuilder(); var off = 0
            while (true) {
                val j = org.json.JSONObject(StateQueries.valueChunk(st, id, seq, off, limit))
                assertTrue(j.getString("chunk"), !j.getString("chunk").contains('�'))
                out.append(j.getString("chunk")); off = j.getInt("offset") + j.getInt("len")
                if (!j.getBoolean("more")) break
            }
            assertEquals("trozos de $limit", value, out.toString())
        }
    }

    @Test fun valueChunkBytesAsHex() {
        val bytes = WireValue.Bytes(byteArrayOf(1, 2, 0xff.toByte()), false, 3)
        val st = SessionStore(ctx, "com.test.sq${n++}"); val id = st.openSession("1", 1, System.currentTimeMillis() - 60_000)
        st.appendBatch(id, listOf(HookDef(0x7000, "state", "La/b;.a"),
            Hook(1, 1, 0x7000, 1, 1, listOf(bytes, s("a"), WireValue.Null, s("w"), WireValue.IntV(0)))))
        val seq = org.json.JSONObject(StateQueries.historyJson(st, id, null, "a.b.a", null, 0, 10)).getJSONArray("rows").getJSONObject(0).getLong("seq")
        val j = org.json.JSONObject(StateQueries.valueChunk(st, id, seq, 0, 16))
        assertEquals(3, j.getInt("total")); assertEquals("hex", j.getString("encoding")); assertEquals("0102ff", j.getString("chunk"))
    }
}
