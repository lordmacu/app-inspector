package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.memory.AllocRun
import com.lordmacu.inspector.memory.AllocSiteReal
import com.lordmacu.inspector.memory.HeapHisto
import com.lordmacu.inspector.memory.TextSearch
import com.lordmacu.inspector.memory.TextTarget
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MemoryStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    companion object {
        fun obj(statics: Boolean = false) = AgentMessage.HeapObject(
            0, 77, "La/b;", 5, 48, 3, 1,
            listOf(HeapField("x", "I", WireValue.IntV(4)), HeapField("s", "Ljava/lang/String;", WireValue.Str("hola", false))), statics,
        )
        val retainer = HeapRef(0, 9, "Lc/D;", 11, "campo e")
        fun hit() = TextHit("…tk-7f3a…", 1, 8, true, false, obj().copy(fields = emptyList()), listOf(retainer), true)
        fun search() = TextSearch(0, 5, "tk-7f3a", false, true, setOf(TextTarget.STRING, TextTarget.BYTES), 9, 3, true, listOf(hit()))
        fun run() = AllocRun(
            0, 100, 64, 2_000_000_000, 10, 800, 4, 1, listOf(HistoRow("La;", 6, 500)),
            listOf(AllocSiteReal("La;", 6, 500, listOf(AllocFrame("Lx;", "m", 12, 7), AllocFrame("Ly;", "n", -1, 3)))),
        )

        /** Siembra una de cada cosa; devuelve el id del histograma. */
        fun seed(s: SessionStore, sid: Long): Long {
            val m = MemoryStore(s) { 123 }
            val h = m.saveHisto(sid, HeapHisto(0, 10, 4, 3, 300, listOf(HistoRow("La;", 1, 100), HistoRow("Lb;", 2, 200))))
            m.saveObject(sid, obj()); m.saveObject(sid, obj(true))
            m.saveTextSearch(sid, search()); m.saveAllocRun(sid, run())
            return h
        }
    }

    @Test fun histoRoundTrip() {
        val s = SessionStore(ctx, "com.ms1").also { it.indexObjects = false }
        val sid = s.openSession("1", 1, 1)
        val id = seed(s, sid)
        assertEquals(listOf(id), MemoryStore.histos(s, sid).map { it.id })
        val h = MemoryStore.histo(s, id)
        assertEquals(listOf("Lb;", "La;"), h.rows.map { it.classSig })  // bytes desc
        assertEquals(300L, h.bytes); assertEquals(4L, h.pauseNs)
        val objs = MemoryStore.objects(s, sid)
        assertEquals(listOf(false, true), objs.map { it.statics })
        assertEquals(obj(), objs[0].copy(reqId = 0))
        val r = MemoryStore.allocRuns(s, sid).single()
        assertEquals(run().copy(id = r.id), r)
    }

    @Test fun textSearchRoundTrip() {
        val s = SessionStore(ctx, "com.ms2").also { it.indexObjects = false }
        val sid = s.openSession("1", 1, 1)
        seed(s, sid)
        val t = MemoryStore.textSearches(s, sid).single()
        assertEquals(search().copy(id = t.id), t)
        assertTrue(t.hits[0].retainersPartial)
    }

    @Test fun deleteSessionCascades() {
        val s = SessionStore(ctx, "com.ms3").also { it.indexObjects = false }
        val a = s.openSession("1", 1, 1); val b = s.openSession("1", 2, 2)
        seed(s, a); seed(s, b)
        s.delete(a)
        for (t in SessionStore.MEM_TABLES) {
            val n = s.readableDatabase.rawQuery("SELECT COUNT(*) FROM $t WHERE session_id=?", arrayOf("$a")).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(t, 0, n)
        }
        assertEquals(1, MemoryStore.histos(s, b).size)
        assertEquals(1, MemoryStore.textSearches(s, b).single().hits.size)
    }

    @Test fun saveOnDeletedSessionFailsTyped() {
        val s = SessionStore(ctx, "com.ms4").also { it.indexObjects = false }
        val sid = s.openSession("1", 1, 1)
        s.delete(sid)
        org.junit.Assert.assertThrows(SessionDeletedException::class.java) { MemoryStore(s).saveObject(sid, obj()) }
    }
}
