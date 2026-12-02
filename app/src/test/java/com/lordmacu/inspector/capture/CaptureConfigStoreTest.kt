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

    @Test fun cap32() {
        CaptureConfigStore.save(tmp.root, "com.x", (1..40).map { CaptureConfig("a.B", "m$it") })
        assertEquals(32, CaptureConfigStore.load(tmp.root, "com.x").size)
    }

    @Test fun damagedLineSkipped() {
        CaptureConfigStore.save(tmp.root, "com.x", listOf(CaptureConfig("a.B", "m")))
        java.io.File(tmp.root, "capture-com.x.txt").appendText("basura\n")
        assertEquals(1, CaptureConfigStore.load(tmp.root, "com.x").size)
    }
}
