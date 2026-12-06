package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CapturePlanner
import com.lordmacu.inspector.capture.CaptureRow
import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.wire.AgentMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class MemoryUiLogicTest {
    @Test fun allocCountsMarkScaled() {
        assertEquals("≈1000 · 16,0 KB", allocCounts(1000, 16384, true))
        assertEquals("3 · 48 B", allocCounts(3, 48, false))
    }

    @Test fun wallClockOfUsesMonotonicAnchorAndRejectsOtherBoots() {
        val nowMono = 100_000_000_000L; val nowWall = 1_800_000_000_000L
        assertEquals(nowWall - 5_000, wallClockOf(nowMono - 5_000_000_000L, nowWall, nowMono, nowWall - 60_000))
        // Captura posterior al ancla (la vista ya estaba abierta): hora actual, no "#id".
        assertEquals(nowWall, wallClockOf(nowMono + 5_000_000, nowWall, nowMono, 0))
        assertNull(wallClockOf(nowMono + 5_000_000_000L, nowWall, nowMono, 0))         // del futuro de verdad
        assertNull(wallClockOf(1, nowWall, nowMono, nowWall - 60_000))  // anterior a la sesión: otro arranque
    }

    @Test fun captureRowLineUsesWallClockOrId() {
        val utc = TimeZone.getTimeZone("UTC")
        val r = CaptureRow(7, 1, 1, "cap.A.a", "()V", 1, 3, 0, 0, "retorno · Token{valor=\"tk\"}")
        val t = (14 * 3600 + 2 * 60 + 31) * 1000L
        assertEquals("14:02:31 · retorno · Token{valor=\"tk\"} · 3 omitidas", captureRowLine(r, t, utc))
        assertEquals("#7 · retorno · Token{valor=\"tk\"} · 3 omitidas", captureRowLine(r, null, utc))
        assertEquals("Reindexada 1 captura con los nombres de ahora", reindexMessage(1))
        assertEquals("Reindexadas 2 capturas con los nombres de ahora", reindexMessage(2))
    }

    @Test fun objectBrowserClearsPageOnPushAndBack() {
        val b = ObjectBrowser()
        val o1 = AgentMessage.HeapObject(0, 1, "com.x.A", 1, 8, null, 0, emptyList())
        val o2 = o1.copy(handle = 2, classSig = "com.x.B")
        b.push(o1, null); b.pageObj = o1.copy(from = 100)
        assertEquals(100, b.shown!!.from)
        b.push(o2, "campo"); assertNull(b.pageObj); assertEquals("A › campo", b.path)
        b.pageObj = o2.copy(from = 100); assertTrue(b.back()); assertNull(b.pageObj); assertEquals("A", b.path)
        assertFalse(b.back())
    }

    @Test fun staticsNoticeExplainsSeveralClasses() {
        assertTrue(staticsNotice(2, true)!!.startsWith("Hay 2 clases"))
        assertEquals(statusMessage(5), staticsNotice(1, true)); assertNull(staticsNotice(1, false))
    }

    @Test fun mappingClassNamesAutocomplete() {
        val d = deob()
        assertEquals(listOf("com.example.app.util.Helper"), d.realClassNames("util.help"))
        assertTrue(d.realClassNames("").isEmpty())
    }

    @Test fun hookNamesMatchPlanAllNames() {
        val a = CaptureConfig("p.one.Util", "run"); val b = CaptureConfig("p.two.Util", "run")
        val s1 = CaptureConfig("p.Calc", "f", "(I)I"); val s2 = CaptureConfig("p.Calc", "f", "(Ljava/lang/String;)I")
        val list = listOf(a, b, s1, s2)
        val names = CapturePlanner.hookNames(list)
        for ((c, p) in CapturePlanner.planAll(list, null)) assertEquals(p.lines.single().split('|')[4], names.getValue(c.key))
        assertTrue(names.getValue(a.key) != names.getValue(b.key))
        assertTrue(names.getValue(a.key).startsWith("cap.Util.run.h"))
    }
}
