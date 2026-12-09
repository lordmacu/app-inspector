package com.lordmacu.inspector.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StealthLaunchLateTest {
    @Test fun antiTamperDetectaPorMarcadores() {
        assertTrue(StealthLaunch.isAntiTamperApp(listOf("libc++_shared.so", "libDexHelper.so", "libranger-jni.so")))
        assertTrue(StealthLaunch.isAntiTamperApp(listOf("libJIAGU.so"))) // case-insensitive
        assertFalse(StealthLaunch.isAntiTamperApp(listOf("libijkplayer.so", "libcrashlytics.so")))
        assertFalse(StealthLaunch.isAntiTamperApp(emptyList()))
    }

    @Test fun focoDumpsysParseaPaquete() {
        val a12 = "    mResumedActivity: ActivityRecord{8e00522 u0 com.example.app3/com.mobile.example.activity.MainAty t2086}"
        assertEquals("com.example.app3", StealthLaunch.focusedPackage(a12))
        assertEquals("com.example.app3", StealthLaunch.focusedPackage("  mCurrentFocus=Window{43bee2b u0 com.example.app3/..MainAty}"))
        assertNull(StealthLaunch.focusedPackage("  mResumedActivity: null"))
        // estilo de otro device: mismo patrón "u0 <pkg>/"
        assertEquals("com.x.y", StealthLaunch.focusedPackage("topResumedActivity=ActivityRecord{abc u0 com.x.y/.Main t9}"))
    }
}
