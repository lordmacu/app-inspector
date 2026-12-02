package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ObjectIndexTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val o = { h: Int -> WireValue.Obj("Lx/A;", h) }

    @Test fun enterArgsGiveRoles() {
        val m = AgentMessage.Enter(1, 1, 0, 1, listOf(o(7), WireValue.Str("s", false), WireValue.Arr("[I", 2, 9)))
        assertEquals(listOf(ObjRef(7, 0, 0), ObjRef(9, 0, 2)), ObjectIndex.refs(m))
    }

    @Test fun exitReturnRole255() {
        assertEquals(listOf(ObjRef(5, 0, 255)), ObjectIndex.refs(AgentMessage.Exit(1, 1, 0, 1, false, o(5))))
        assertTrue(ObjectIndex.refs(AgentMessage.Exit(1, 1, 0, 1, false, WireValue.Void)).isEmpty())
    }

    @Test fun hookValuesAndObjId() {
        val m = AgentMessage.Hook(1, 1, 2, 0, 0x1_0000_0003L, listOf(WireValue.IntV(1), o(8)))
        assertEquals(listOf(ObjRef(8, 1, 1), ObjRef(3, 1, 256)), ObjectIndex.refs(m))
    }

    @Test fun boxedAndStringsHaveNoRefs() {
        val m = AgentMessage.Enter(
            1, 1, 0, 1,
            listOf(WireValue.Boxed("La;", WireValue.IntV(1)), WireValue.Str("x", true), WireValue.Bytes(byteArrayOf(1), false, 1)),
        )
        assertTrue(ObjectIndex.refs(m).isEmpty())
    }

    private fun msgs() = listOf<AgentMessage>(AgentMessage.HookDef(1, "net", "tls")) +
        (1..50).flatMap { i ->
            listOf(
                AgentMessage.Enter(i.toLong(), 1, 0, 1, listOf(o(i), o(i + 1))),
                AgentMessage.Exit(i.toLong(), 1, 0, 1, false, o(i)),
                AgentMessage.Hook(i.toLong(), 1, 1, 0, i.toLong(), listOf(o(i))),
            )
        }

    private fun refs(s: SessionStore, id: Long) = s.readableDatabase.rawQuery(
        "SELECT hash,src,seq,role FROM obj_refs WHERE session_id=? ORDER BY hash,src,seq,role", arrayOf("$id"),
    ).use { c -> buildList { while (c.moveToNext()) add(listOf(c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3))) } }

    private fun liveAndBare(pkg: String): Triple<SessionStore, Long, List<List<Long>>> {
        val s = SessionStore(ctx, pkg)
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, msgs())
        val live = refs(s, id)
        s.writableDatabase.execSQL("DELETE FROM obj_refs"); s.writableDatabase.execSQL("UPDATE sessions SET obj_index=0")
        return Triple(s, id, live)
    }

    @Test fun backfillEqualsLiveIndex() {
        val (s, id, live) = liveAndBare("com.oi.eq")
        assertTrue(live.isNotEmpty()); assertFalse(s.sessions().single().objIndexed)
        assertTrue(ObjectIndex.backfill(s, id, 7, { false }) {})
        assertEquals(live, refs(s, id)); assertTrue(s.sessions().single().objIndexed)
    }

    @Test fun backfillCancelledThenResumedHasNoDuplicates() {
        val (s, id, live) = liveAndBare("com.oi.res")
        var calls = 0
        assertFalse(ObjectIndex.backfill(s, id, 10, { ++calls > 3 }) {})
        assertFalse(s.sessions().single().objIndexed)
        assertTrue(refs(s, id).size in 1 until live.size)
        assertTrue(ObjectIndex.backfill(s, id, 10, { false }) {})
        assertEquals(live, refs(s, id))
    }

    @Test fun setNativeLibsRoundTrip() {
        val s = SessionStore(ctx, "com.oi.nl")
        val id = s.openSession("1", 1, 1)
        assertEquals(null, s.sessions().single().nativeLibs)
        s.setNativeLibs(id, "[{\"t\":1}]")
        assertEquals("[{\"t\":1}]", s.sessions().single().nativeLibs)
    }

    @Test fun deleteSessionRemovesObjRefs() {
        val s = SessionStore(ctx, "com.oi.del")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, msgs())
        assertTrue(refs(s, id).isNotEmpty())
        s.delete(id)
        assertEquals(0L, s.readableDatabase.rawQuery("SELECT COUNT(*) FROM obj_refs", null).use { it.moveToFirst(); it.getLong(0) })
    }
}
