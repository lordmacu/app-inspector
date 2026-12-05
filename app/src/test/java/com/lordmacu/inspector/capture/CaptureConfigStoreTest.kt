package com.lordmacu.inspector.capture

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureConfigStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun roundTrip() {
        val l = listOf(
            CaptureConfig("a.B", "m"),
            CaptureConfig("a.C", "n", "(I)V", 5, copyThis = false, copyRet = false, perSec = 7, burst = 9, nodes = 11, bytes = 13, ms = 4, on = false),
        )
        CaptureConfigStore.save(tmp.root, "com.x", l)
        assertEquals(l, CaptureConfigStore.load(tmp.root, "com.x"))
        assertTrue(CaptureConfigStore.load(tmp.root, "com.otra").isEmpty())
    }

    @Test fun predicateSurvivesRoundTripAndOldLinesLoadAsFalse() {
        val l = listOf(CaptureConfig("a.B", "m", "(I)[B", perSec = 5, burst = 5, predicate = true), CaptureConfig("a.B", "n"))
        CaptureConfigStore.save(tmp.root, "com.x", l)
        assertEquals(l, CaptureConfigStore.load(tmp.root, "com.x"))
        java.io.File(tmp.root, "capture-com.y.txt").writeText("a.B\tn\t\t3\ttrue\ttrue\ttrue\t1\t1\t1\t1\t1\ttrue\n")  // formato anterior: 13 campos
        assertFalse(CaptureConfigStore.load(tmp.root, "com.y").single().predicate)
    }

    @Test fun cap64() {
        CaptureConfigStore.save(tmp.root, "com.x", (1..70).map { CaptureConfig("a.B", "m$it") })
        assertEquals(64, CaptureConfigStore.load(tmp.root, "com.x").size)
    }

    @Test fun escapesTabNewlineBackslash() {
        val l = listOf(CaptureConfig("a.B", "m\tx\\y", "(I)\nV"))
        CaptureConfigStore.save(tmp.root, "com.x", l)
        assertEquals(l, CaptureConfigStore.load(tmp.root, "com.x"))
    }

    @Test fun dedupesByKeyAndReportsTrim() {
        assertEquals(0, CaptureConfigStore.save(tmp.root, "com.x", listOf(CaptureConfig("a.B", "m"), CaptureConfig("a.B", "m", depth = 2))))
        assertEquals(2, CaptureConfigStore.load(tmp.root, "com.x").single().depth)
        assertEquals(6, CaptureConfigStore.save(tmp.root, "com.x", (1..70).map { CaptureConfig("a.B", "m$it") }))
    }

    @Test fun stackFalseRoundTripsAndOldLinesLoadWithStackTrue() {
        val l = listOf(CaptureConfig("a.B", "m", stack = false), CaptureConfig("a.C", "n", predicate = true, stack = false), CaptureConfig("a.D", "o"))
        CaptureConfigStore.save(tmp.root, "com.x", l)
        assertEquals(l, CaptureConfigStore.load(tmp.root, "com.x"))
        java.io.File(tmp.root, "capture-com.y.txt").writeText("a.B\tn\t\t3\ttrue\ttrue\ttrue\t1\t1\t1\t1\t1\ttrue\n")  // formato viejo, 13 campos
        assertTrue(CaptureConfigStore.load(tmp.root, "com.y").single().stack)
    }

    @Test fun outOfRangeClampedOnLoadAndBadBooleanSkipped() {
        CaptureConfigStore.save(tmp.root, "com.x", listOf(CaptureConfig("a.B", "m", depth = 999, ms = 500)))
        val f = java.io.File(tmp.root, "capture-com.x.txt")
        f.appendText("a.B\tn\t\t3\tquizas\ttrue\ttrue\t1\t1\t1\t1\t1\ttrue\n")
        val l = CaptureConfigStore.load(tmp.root, "com.x")
        assertEquals(1, l.size); assertEquals(8, l[0].depth); assertEquals(20, l[0].ms)
    }

    @Test fun concurrentSavesLeaveValidFile() {
        val ts = (1..8).map { i -> Thread { repeat(20) { CaptureConfigStore.save(tmp.root, "com.x", listOf(CaptureConfig("a.B", "m$i"))) } } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(1, CaptureConfigStore.load(tmp.root, "com.x").size)
        assertEquals(listOf("capture-com.x.txt"), tmp.root.list()!!.toList())
    }

    @Test fun damagedLineSkipped() {
        CaptureConfigStore.save(tmp.root, "com.x", listOf(CaptureConfig("a.B", "m")))
        java.io.File(tmp.root, "capture-com.x.txt").appendText("basura\n")
        assertEquals(1, CaptureConfigStore.load(tmp.root, "com.x").size)
    }
}
