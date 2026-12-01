package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class InspectorSettingsTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun setEnabledWritesFileAtomicallySorted() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        s.setEnabled("com.a", true)
        val f = File(ctx.filesDir, "enabled-apps.txt")
        assertEquals("com.a\n", f.readText())
        s.setEnabled("com.0", true)
        assertEquals("com.0\ncom.a\n", f.readText())
        assertEquals(setOf("com.a", "com.0"), s.enabledApps.first())
        s.setEnabled("com.a", false)
        assertEquals("com.0\n", f.readText())
        assertFalse(File(ctx.filesDir, "enabled-apps.txt.tmp").exists())
    }

    @Test fun getInstanceReturnsSameInstance() {
        assertSame(InspectorSettings.getInstance(ctx), InspectorSettings.getInstance(ctx))
    }

    @Test fun filtersDefaultAndEffectiveIncludeMuted() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        assertEquals(FilterSet.APP_PRESET, s.filters("com.a").first())
        s.mute("com.a", "1.0", "com.noisy.")
        assertEquals(setOf("com.noisy."), s.muted("com.a", "1.0").first())
        assertTrue(s.muted("com.a", "2.0").first().isEmpty())
        val eff = s.effective("com.a", "1.0").first()
        assertTrue("com.noisy." in eff.exclude)
        assertTrue(eff.exclude.containsAll(FilterSet.APP_PRESET.exclude))
        s.setFilters("com.a", FilterSet(listOf("com.a."), listOf("x.")))
        assertEquals(FilterSet(listOf("com.a."), listOf("x.")), s.filters("com.a").first())
        assertEquals(listOf("x.", "com.noisy."), s.effective("com.a", "1.0").first().exclude)
    }
}
