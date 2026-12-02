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
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class SnapshotStoreTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val store = SessionStore(ctx, "com.snap.test")

    @After fun tearDown() { store.close(); File(ctx.filesDir, "shots").deleteRecursively() }

    private val snap = UiSnapshot("com.snap.test", 42, listOf(UiNode(0, -1, 0, "android.view.View", null, "hola", null, 0, 0, 10, 10, false, true, true, 0)), false, 1080, 2400)
    private val png = byteArrayOf(1, 2, 3, 4)

    @Test fun roundTripTreeAndPng() {
        val sid = store.openSession("1.0", 1, 0)
        val id = SnapshotStore.save(store, sid, snap, png, "MainActivity", 9)
        assertEquals(listOf(SnapshotInfo(id, 42, "MainActivity", 9)), SnapshotStore.list(store, sid))
        val (s, f) = SnapshotStore.load(store, id)
        assertEquals(snap, s)
        assertArrayEquals(png, f.readBytes())
        assertEquals(File(File(ctx.filesDir, "shots/com.snap.test/$sid"), "$id.png").absolutePath, f.absolutePath)
        // la fila guarda solo el nombre relativo
        store.readableDatabase.rawQuery("SELECT png FROM ui_snapshots WHERE id=?", arrayOf("$id")).use { it.moveToFirst(); assertEquals("$id.png", it.getString(0)) }
    }

    @Test fun deleteSessionRemovesShotsDir() {
        val sid = store.openSession("1.0", 1, 0)
        val other = store.openSession("1.0", 2, 0)
        SnapshotStore.save(store, sid, snap, png, null, 0)
        val keep = SnapshotStore.save(store, other, snap, png, null, 0)
        store.delete(sid)
        assertFalse(store.shotsDir(sid).exists())
        assertTrue(SnapshotStore.list(store, sid).isEmpty())
        assertTrue(SnapshotStore.load(store, keep).second.isFile)
    }

    @Test fun loadRejectsPathTraversalInRow() {
        val sid = store.openSession("1.0", 1, 0)
        val id = SnapshotStore.save(store, sid, snap, png, null, 0)
        store.writableDatabase.execSQL("UPDATE ui_snapshots SET png='../../x.png' WHERE id=?", arrayOf<Any>(id))
        val r = runCatching { SnapshotStore.load(store, id) }
        assertTrue(r.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun concurrentSavesGetDistinctIdsAndFiles() {
        val sid = store.openSession("1.0", 1, 0)
        val go = CountDownLatch(1)
        val ids = java.util.Collections.synchronizedList(ArrayList<Long>())
        val ts = (1..8).map { n -> thread { go.await(); ids += SnapshotStore.save(store, sid, snap, byteArrayOf(n.toByte()), null, 0) } }
        go.countDown(); ts.forEach { it.join() }
        assertEquals(8, ids.toSet().size)
        ids.forEach { assertTrue(SnapshotStore.load(store, it).second.isFile) }
    }

    @Test fun startupSweepRemovesFoldersWithoutSession() {
        val sid = store.openSession("1.0", 1, 0)
        SnapshotStore.save(store, sid, snap, png, null, 0)
        val orphan = store.shotsDir(9999).also { it.mkdirs(); File(it, "1.png").writeBytes(png) }
        store.close()
        SessionStore(ctx, "com.snap.test").also { it.writableDatabase; it.close() } // onOpen
        assertFalse(orphan.exists())
        assertTrue(store.shotsDir(sid).exists())
    }
}
