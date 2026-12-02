package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val S = 1_000_000_000L
private fun span(id: Long, kind: ScreenKind, name: String, parent: Long?, start: Long, end: Long?) =
    ScreenSpan(id, kind, name, id, parent, start, end, 0, null)

class ScreensPanelLogicTest {
    private val raw = NameResolver.Raw

    @Test fun indentsChildrenUnderActivity() {
        val rows = screenRows(
            listOf(
                span(1, ScreenKind.ACTIVITY, "com.x.ViewsActivity", null, 0, null),
                span(2, ScreenKind.FRAGMENT, "com.x.ListaFragment", 1, 1 * S, 2 * S),
                span(3, ScreenKind.FRAGMENT, "com.x.DetalleFragment", 1, 2 * S, null),
                span(4, ScreenKind.DIALOG, "com.x.AvisoDialog", 3, 3 * S, null),
            ),
            raw, 10 * S,
        )
        assertEquals(listOf(0, 1, 1, 2), rows.map { it.indent })
        assertEquals(listOf("ViewsActivity", "ListaFragment", "DetalleFragment", "AvisoDialog"), rows.map { it.title })
        assertEquals("1 s", rows[1].duration)
        assertEquals("en curso", rows[0].duration)
    }

    @Test fun mappingGivesRealTitles() {
        val rows = screenRows(listOf(span(1, ScreenKind.ACTIVITY, "a.a", null, 0, null)), NameResolver.of(deob()), S)
        assertEquals("Helper", rows.single().title)
    }

    @Test fun relativeTimeInSpanish() {
        assertEquals("hace 3 s", relativeTime(3 * S))
        assertEquals("hace 2 min", relativeTime(125 * S))
        assertEquals("ahora", relativeTime(S / 2))
        assertEquals("hace 2 h", relativeTime(2 * 3600 * S))
    }

    @Test fun openSpanShowsAhora() {
        val open = listOf(
            span(1, ScreenKind.ACTIVITY, "com.x.ViewsActivity", null, 0, null),
            span(2, ScreenKind.FRAGMENT, "com.x.DetalleFragment", 1, S, null),
            span(3, ScreenKind.NAV, "detalle/{id}", 1, S, null),
            span(4, ScreenKind.DIALOG, "com.x.AvisoDialog", 1, 2 * S, null),
        )
        assertEquals("Ahora: DetalleFragment · ruta detalle/{id} · diálogo AvisoDialog", nowText(open, raw))
        assertEquals("Ahora: ViewsActivity", nowText(open.take(1), raw))
        assertEquals("Ahora: sin pantalla abierta", nowText(listOf(span(1, ScreenKind.ACTIVITY, "x", null, 0, 5)), raw))
    }

    @Test fun navigationRightAfterATapIsInferred() {
        val spans = listOf(
            span(1, ScreenKind.NAV, "inicio", null, 0, 5 * S),
            span(2, ScreenKind.NAV, "detalle/{id}", null, 5 * S, null),
            span(3, ScreenKind.NAV, "otra", null, 9 * S, null),
        )
        val rows = screenRows(spans, raw, 20 * S, tapTimes = listOf(5 * S - 300_000_000L))
        assertEquals(listOf(false, true, false), rows.map { it.inferredTap })
        // más allá de 700 ms ya no es el toque
        assertFalse(isTapBefore(0, 701_000_000L))
        assertTrue(isTapBefore(0, 700_000_000L))
        // un listener que navega dentro de onClick abre el tramo unos ms antes de que llegue la marca
        assertTrue(isTapBefore(100_000_000L, 0))
    }

    @Test fun tapUsesLastClickHookAtOrBeforeTheMark() {
        val defs = mapOf(1 to HookDef(1, "ui", "ui.click"), 2 to HookDef(2, "ui", "ui.longclick"))
        fun click(seq: Long, id: Int, ts: Long, listener: WireValue) =
            HookRow(seq, Hook(ts, 1, id, 0, 0, listOf(WireValue.Obj("Landroid/widget/Button;", 1), listener, WireValue.IntV(0x7f0a0001))))
        val clicks = listOf(
            click(1, 1, 1 * S, WireValue.Null),
            click(2, 1, 3 * S, WireValue.Obj("Lcom/x/AbrirDetalle;", 7)),
        )
        val taps = listOf(UiMark(3 * S + 5_000_000L, 1, "android.widget.Button"), UiMark(30 * S, 1, "android.widget.TextView"))
        val rows = correlateTaps(taps, clicks, defs, raw)
        assertEquals("com.x.AbrirDetalle", rows[0].listener)
        assertEquals("id 0x7f0a0001", rows[0].viewHint)
        assertNull(rows[1].listener)  // sin gancho dentro de 2 s
    }
}
