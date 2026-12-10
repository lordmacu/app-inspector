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
        assertNull(StealthLaunch.focusedPackage("  mResumedActivity: null\n  * ActivityRecord{a u0 com.paused.app/.Main t1}"))
        // estilo de otro device: mismo patrón "u0 <pkg>/"
        assertEquals("com.x.y", StealthLaunch.focusedPackage("topResumedActivity=ActivityRecord{abc u0 com.x.y/.Main t9}"))
    }

    @Test fun focoPrefiereLaActividadResumidaEnVolcadoMultiseccion() {
        // En un volcado real con varias secciones, el PRIMER `u0 <pkg>/` puede ser una app NO resumida (pausada / en
        // el back stack). focusedPackage debe devolver la RESUMIDA, no el primer match, o asentaríamos sobre la app
        // equivocada y el agente entraría en el splash.
        val multi = """
            ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)
              Display #0 rootTasks:
                * Task{aaa #12 visible=true}
                    mLastPausedActivity: ActivityRecord{bbb u0 com.android.launcher3/.Launcher t12}
                * Task{ccc #13 A=com.example.app3}
                    topResumedActivity=ActivityRecord{ddd u0 com.example.app3/.MainAty t13}
        """.trimIndent()
        assertEquals("com.example.app3", StealthLaunch.focusedPackage(multi))
    }
}
