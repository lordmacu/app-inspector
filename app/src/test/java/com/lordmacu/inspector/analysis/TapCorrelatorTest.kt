package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapCorrelatorTest {
    private val ms = 1_000_000L
    private val main = 100
    private val defs = mapOf(1 to HookDef(1, "ui", "ui.click"), 2 to HookDef(2, "ui", "ui.longclick"))

    private fun click(seq: Long, ts: Long, tid: Int = main, id: Int = 1, phase: Int = 0) = HookRow(
        seq, Hook(ts * ms, tid, id, phase, 0, listOf(WireValue.Obj("Lcom/x/Btn;", 1), WireValue.Obj("Lcom/x/AlTocar;", 2), WireValue.IntV(0x7f01))),
    )
    private fun mark(ts: Long, kind: Int = 1, text: String = "Analizar", id: String = "boton_analisis") =
        UiMark(ts * ms, kind, "android.widget.Button", id, text)
    private fun span(id: Long, k: ScreenKind, name: String, start: Long) = ScreenSpan(id, k, name, 0, null, start * ms, null, 0, null)
    private fun taps(c: List<HookRow>, m: List<UiMark> = emptyList(), s: List<ScreenSpan> = emptyList()) =
        TapCorrelator.taps(c, defs, m, s, main)

    @Test fun viewsTapIsUiClickEntry() {
        val t = taps(listOf(click(1, 1000)), listOf(mark(1030)))
        assertEquals(1, t.size)
        assertEquals(TapKind.CLICK, t[0].kind); assertEquals(1000 * ms, t[0].ts); assertEquals(1L, t[0].hookSeq)
        assertEquals("Analizar", t[0].text); assertEquals("boton_analisis", t[0].viewId); assertEquals("com.x.AlTocar", t[0].listener)
    }

    @Test fun withoutMarkOnlyListenerAndHookId() {
        val t = taps(listOf(click(1, 1000)), listOf(mark(1600)))   // la marca llega 600 ms después: no es de este clic
        assertNull(t[0].text); assertEquals("0x7f01", t[0].viewId); assertEquals("com.x.AlTocar", t[0].listener)
    }

    @Test fun longClickKind() {
        val t = taps(listOf(click(1, 1000, id = 2)), listOf(mark(1010, kind = 2)))
        assertEquals(TapKind.LONG_CLICK, t[0].kind)
    }

    @Test fun eachMarkUsedOnce() {
        val t = taps(listOf(click(1, 1000), click(2, 1100)), listOf(mark(1150, text = "A")))
        assertEquals(listOf(null, "A"), t.map { it.text })   // la marca va al clic más cercano anterior a ella
    }

    @Test fun composeNavAnchorFlaggedApprox() {
        val t = taps(emptyList(), s = listOf(span(1, ScreenKind.NAV, "detalle/{id}", 5000)))
        assertEquals(TapKind.SCREEN, t.single().kind); assertEquals("detalle/{id}", t.single().screen)
        assertTrue(t.none { it.kind == TapKind.CLICK })
        val run = TapCorrelator.correlate(t.single(), main, emptyList(), emptyMap())
        assertTrue(run.approximate); assertEquals(5000 * ms - 300 * ms, run.anchorTs)
        assertFalse(TapCorrelator.correlate(taps(listOf(click(1, 1000))).single(), main, emptyList(), emptyMap()).approximate)
    }

    @Test fun nonScreenKindsIgnored() {
        assertEquals(emptyList<Tap>(), taps(emptyList(), s = listOf(span(1, ScreenKind.WINDOW, "w", 10), span(2, ScreenKind.A11Y, "a", 20))))
    }

    @Test fun screenSpanAfterUiClickIsNotListedTwice() {
        val t = taps(listOf(click(1, 1000)), s = listOf(span(1, ScreenKind.ACTIVITY, "com.x.Detalle", 1400), span(2, ScreenKind.NAV, "otra", 1600)))
        assertEquals(listOf(TapKind.CLICK, TapKind.SCREEN), t.map { it.kind })
        assertEquals("com.x.Detalle", t[0].screen); assertEquals("otra", t[1].screen)
    }

    @Test fun uiClickOnOtherThreadIgnored() {
        val t = taps(listOf(click(1, 1000, tid = 7)), s = listOf(span(1, ScreenKind.NAV, "n", 1100)))
        assertEquals(listOf(TapKind.SCREEN), t.map { it.kind })   // sin clic del principal el tramo sí cuenta
    }

    @Test fun returnPhaseAndOtherHooksIgnored() {
        assertEquals(emptyList<Tap>(), taps(listOf(click(1, 1000, phase = 1), click(2, 1000, id = 9))))
    }

    @Test fun sortedByTsWithIndexes() {
        val t = taps(listOf(click(1, 3000), click(2, 1000)), s = listOf(span(1, ScreenKind.NAV, "n", 2000)))
        assertEquals(listOf(1000L, 2000L, 3000L), t.map { it.ts / ms }); assertEquals(listOf(0, 1, 2), t.map { it.index })
    }

    // ---- correlate ----
    private val tap = Tap(0, TapKind.CLICK, 1000 * ms, 1, null, null, null, null, null)
    private fun edge(kind: String, ptid: Int, pts: Long, rtid: Int, rs: Long, re: Long? = rs + 10) =
        AsyncEdge(kind, 1, ptid, pts * ms, rtid, rs * ms, re?.times(ms))
    private fun run(edges: List<AsyncEdge>, active: Map<Int, LongRange> = emptyMap(), maxHops: Int = 4) =
        TapCorrelator.correlate(tap, main, edges, active, maxHops = maxHops)

    @Test fun handlerExecutorThreadFollowed() {
        val r = run(
            listOf(
                edge("msg", main, 1005, 11, 1010), edge("exec", main, 1006, 12, 1011),
                edge("thread", main, 1007, 13, 1012), edge("co", 11, 1015, 14, 1020),
            ),
        )
        assertEquals(listOf(null, "Handler", "Executor", "Thread", "corrutina"), r.slices.map { it.via })
        assertEquals(listOf(main, 11, 12, 13, 14), r.slices.map { it.tid }); assertEquals(listOf(0, 1, 1, 1, 2), r.slices.map { it.hop })
    }

    @Test fun hopLimit4() {
        val chain = (0 until 6).map { edge("msg", if (it == 0) main else 20 + it - 1, 1006 + it * 10L, 20 + it, 1010 + it * 10L, 1018 + it * 10L) }
        val r = run(chain)
        assertEquals(listOf(0, 1, 2, 3, 4), r.slices.map { it.hop })
        assertEquals(4, run(chain, maxHops = 4).slices.last().hop)
    }

    @Test fun runStartingAfterWindowExcluded() {
        val r = run(listOf(edge("msg", main, 1100, 11, 1000 + 2500)))
        assertEquals(1, r.slices.size)
    }

    @Test fun postOutsideIncludedSliceIgnored() {
        // post del hilo 11 pero antes de que su tramo exista, y post del hilo 99 que nunca se incluyó
        val r = run(listOf(edge("msg", main, 1010, 11, 1020, 1030), edge("exec", 11, 1005, 12, 1040), edge("exec", 99, 1050, 13, 1060)))
        assertEquals(listOf(main, 11), r.slices.map { it.tid })
    }

    @Test fun postBeforeTapIgnored() {
        assertEquals(1, run(listOf(edge("msg", main, 900, 11, 1010))).slices.size)
    }

    @Test fun unrelatedThreadGoesToOthers() {
        val r = run(
            listOf(edge("msg", main, 1005, 11, 1010)),
            mapOf(11 to (900L * ms..1500L * ms), 55 to (1100L * ms..1200L * ms), 66 to (5000L * ms..6000L * ms)),
        )
        assertEquals(listOf(55), r.others.map { it.tid })   // 11 tiene traspaso; 66 fuera de ventana; 55 sin relación
        assertEquals(listOf(main, 11), r.slices.map { it.tid })
    }

    @Test fun longClickMarkNeedsLongClickHook() {
        assertNull(taps(listOf(click(1, 1000)), listOf(mark(1010, kind = 2)))[0].text)
    }

    @Test fun secondAbsorbedSpanIsKept() {
        val t = taps(listOf(click(1, 1000)), s = listOf(span(1, ScreenKind.ACTIVITY, "a", 1100), span(2, ScreenKind.NAV, "b", 1200)))
        assertEquals(listOf(TapKind.CLICK, TapKind.SCREEN), t.map { it.kind }); assertEquals("b", t[1].screen)
    }

    @Test fun runEndIsClippedToWindow() {
        val r = run(listOf(edge("msg", main, 1005, 11, 1010, 99_000)))
        assertEquals(r.windowEnd, r.slices[1].to)
    }

    @Test fun postsSearchedInsideContainingMainMsgRun() {
        val edges = listOf(
            edge("msg", 5, 900, main, 990, 1100),       // msg run del principal que contiene el toque (1000)
            edge("exec", main, 1050, 12, 1060),         // dentro del run: sí
            edge("exec", main, 1500, 13, 1510),         // después del run (otro mensaje): no
        )
        assertEquals(listOf(main, 12), run(edges).slices.map { it.tid })
    }

    @Test fun sliceCapBoundsFanOut() {
        val fan = (0 until 5000).map { edge("exec", main, 1001, 1000 + it, 1002) }
        assertTrue(run(fan).slices.size <= TapCorrelator.MAX_SLICES)
    }
}
