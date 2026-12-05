package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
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

    @Test fun disableWhoseFileWriteFailsKeepsStoreSoSyncCannotResurrect() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        s.setEnabled("com.res", true)
        val f = File(ctx.filesDir, "enabled-apps.txt")
        f.delete(); File(f, "x").apply { parentFile!!.mkdirs(); writeText("x") }  // directorio no vacío: el rename falla
        try {
            assertTrue(runCatching { s.setEnabled("com.res", false) }.isFailure)
            assertTrue("DataStore no debe decir deshabilitada si el archivo no lo refleja", "com.res" in s.enabledApps.first())
        } finally { f.deleteRecursively() }
        s.setEnabled("com.res", false)
        s.syncEnabledFile()
        assertFalse("com.res" in s.enabledApps.first())
    }

    @Test fun concurrentTogglesLeaveFileEqualToStore() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        // Hilos reales + barrera: las corrutinas no se intercalan lo bastante para exponer la carrera edit/escritura.
        val n = 16
        val pool = java.util.concurrent.Executors.newFixedThreadPool(n)
        try {
            repeat(300) { round ->
                val start = java.util.concurrent.CountDownLatch(1)
                val fs = List(n) { i -> pool.submit { start.await(); runBlocking { s.setEnabled("com.race.$i", (i + round) % 3 != 0) } } }
                start.countDown()
                fs.forEach { it.get() }
                val onDisk = File(ctx.filesDir, "enabled-apps.txt").readText().lines().filter { it.isNotEmpty() }.toSet()
                assertEquals("ronda $round", s.enabledApps.first(), onDisk)
            }
        } finally { pool.shutdown() }
    }

    @Test fun interveneDefaultsOffPerApp() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        assertFalse(s.intervene("com.iv.a").first())
        s.setIntervene("com.iv.a", true)
        assertTrue(s.intervene("com.iv.a").first())
        assertFalse(s.intervene("com.iv.b").first())
        s.setIntervene("com.iv.a", false)
        assertFalse(s.intervene("com.iv.a").first())
    }

    @Test fun exportOnCloseDefaultsOff() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        assertFalse(s.exportOnClose.first())
        s.setExportOnClose(true)
        assertTrue(s.exportOnClose.first())
    }

    @Test fun getInstanceReturnsSameInstance() {
        assertSame(InspectorSettings.getInstance(ctx), InspectorSettings.getInstance(ctx))
    }

    @Test fun getInstanceIsAtomicAcrossThreads() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        val start = java.util.concurrent.CountDownLatch(1)
        val futures = List(16) { pool.submit<InspectorSettings> { start.await(); InspectorSettings.getInstance(ctx) } }
        start.countDown()
        val all = futures.map { it.get() }.toSet()
        pool.shutdown()
        assertEquals(1, all.size)
    }

    @Test fun syncEnabledFileRestoresFileFromDataStore() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        s.setEnabled("com.sync", true)
        val f = File(ctx.filesDir, "enabled-apps.txt")
        f.writeText("")  // desfasado (p. ej. borrado o escrito por una versión vieja)
        s.syncEnabledFile()
        assertEquals(s.enabledApps.first().sorted().joinToString("") { "$it\n" }, f.readText())
        assertTrue(f.readText().contains("com.sync\n"))
    }

    @Test fun syncEnabledFileMergesDirectFileEditsIntoDataStore() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        s.setEnabled("com.sync.store", true)  // en DataStore
        val f = File(ctx.filesDir, "enabled-apps.txt")
        // un script/e2e/adb añade una app escribiendo el archivo directo (no pasa por DataStore); una línea basura se ignora
        f.writeText("com.sync.store\ncom.android.mgandroid\n/no-valido\n")
        s.syncEnabledFile()
        val store = s.enabledApps.first()
        assertTrue(store.contains("com.android.mgandroid"))  // promovida a la fuente de verdad: sobrevive al próximo rebuild
        assertFalse(store.contains("/no-valido"))            // basura filtrada por PackageGuard
        assertTrue(f.readText().contains("com.android.mgandroid\n"))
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

    @Test fun allowCallDefaultsOff() = runBlocking {
        val s = InspectorSettings.getInstance(ctx)
        assertFalse(s.allowCall("com.z").first())
        s.setAllowCall("com.z", true)
        assertTrue(s.allowCall("com.z").first())
        assertEquals(setOf("com.z"), s.allowCallApps())
    }
}
