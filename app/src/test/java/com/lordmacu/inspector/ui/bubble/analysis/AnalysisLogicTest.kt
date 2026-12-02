package com.lordmacu.inspector.ui.bubble.analysis

import com.lordmacu.inspector.analysis.Tap
import com.lordmacu.inspector.analysis.TapKind
import com.lordmacu.inspector.analysis.ThreadSlice
import com.lordmacu.inspector.analysis.ValueHit
import com.lordmacu.inspector.ui.NameResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnalysisLogicTest {
    @Test fun durationsInSpanish() {
        assertEquals("850 µs", durationText(850_000)); assertEquals("12,3 ms", durationText(12_340_000))
        assertEquals("1,4 s", durationText(1_400_000_000)); assertEquals("0 µs", durationText(0))
        assertEquals("1,0 s", durationText(999_960_000)); assertEquals("999,9 ms", durationText(999_900_000))
    }

    @Test fun tapRowFormat() {
        val t = Tap(0, TapKind.CLICK, 5, 1, "Analizar", "boton", null, "com.lordmacu.fixture.analisis.AlTocar", null)
        assertEquals("14:02:11 · «Analizar» · AlTocar", tapRow(t, NameResolver.Raw) { "14:02:11" })
        assertEquals("0x7f01 · AlTocar", tapRow(t.copy(text = null, viewId = "0x7f01"), NameResolver.Raw))
        val s = Tap(1, TapKind.SCREEN, 5, null, null, null, null, null, "com.x.Detalle")
        assertEquals("→ Detalle", tapRow(s, NameResolver.Raw))
    }

    @Test fun sliceLabelWithHop() {
        assertEquals("fx-handler · vía Handler (salto 1)", sliceLabel(ThreadSlice(1, 0, 1, "Handler", 1), "fx-handler"))
        assertEquals("main", sliceLabel(ThreadSlice(1, 0, 1, null, 0), "main"))
    }

    @Test fun indexProgressNullWhenCaughtUp() {
        assertNull(indexProgress(100, 100)); assertNull(indexProgress(0, 0))
        assertEquals("Indexando la sesión… 62 %", indexProgress(62, 100))
        assertEquals("Indexando la sesión… 99 %", indexProgress(99_999, 100_000))
    }

    @Test fun hitLabels() {
        assertEquals("← retorno de Origen.token", hitLabel(ValueHit(1, 0, 1, 255, 1, "← retorno de Origen.token", "v")))
        assertEquals("respuesta de red", hitLabel(ValueHit(1, 2, 1, 301, 0, "", "v")))
        assertEquals("→ arg2", hitLabel(ValueHit(1, 0, 1, 2, 1, "", "v")))
    }
}
