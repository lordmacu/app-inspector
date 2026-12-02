package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.ui.inspect.UiNode
import com.lordmacu.inspector.ui.inspect.UiSnapshot
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class SnapshotStoreTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val store = SessionStore(ctx, "com.snap.test")
    private val dir = File(ctx.cacheDir, "shots-test")

    @After fun tearDown() { store.close(); dir.deleteRecursively() }

    private val snap = UiSnapshot("com.snap.test", 42, listOf(UiNode(0, -1, 0, "android.view.View", null, "hola", null, 0, 0, 10, 10, false, true, true, 0)), false)
    private val png = byteArrayOf(1, 2, 3, 4)

    @Test fun roundTripTreeAndPng() {
        val sid = store.openSession("1.0", 1, 0)
        val id = SnapshotStore.save(store, dir, sid, snap, png, "MainActivity", 9)
        assertEquals(listOf(SnapshotInfo(id, 42, "MainActivity", 9)), SnapshotStore.list(store, sid))
        val (s, f) = SnapshotStore.load(store, id)
        assertEquals(snap, s)
        assertArrayEquals(png, f.readBytes())
        assertEquals(File(File(dir, "$sid"), "$id.png").absolutePath, f.absolutePath)
    }

    @Test fun deleteSessionRemovesShotsDir() {
        val sid = store.openSession("1.0", 1, 0)
        val other = store.openSession("1.0", 2, 0)
        SnapshotStore.save(store, dir, sid, snap, png, null, 0)
        val keep = SnapshotStore.save(store, dir, other, snap, png, null, 0)
        SnapshotStore.deleteSession(store, dir, sid)
        assertFalse(File(dir, "$sid").exists())
        assertTrue(SnapshotStore.list(store, sid).isEmpty())
        assertTrue(SnapshotStore.load(store, keep).second.isFile)
    }
}
