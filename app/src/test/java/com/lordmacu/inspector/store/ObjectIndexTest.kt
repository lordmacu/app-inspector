package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ObjectIndexTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val opened = ArrayList<SessionStore>()
    private fun mk(pkg: String, index: Boolean = true) = SessionStore(ctx, pkg).also { it.indexObjects = index; opened += it }

    @After fun closeStores() { opened.forEach { runCatching { it.close() } }; opened.clear() }

    private fun waitIndexed(s: SessionStore) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!s.sessions().single().objIndexed && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(s.sessions().single().objIndexed)
    }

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

    @Test fun hookWithObjIdZeroHasNoThisRef() {
        assertEquals(listOf(ObjRef(8, 1, 0)), ObjectIndex.refs(AgentMessage.Hook(1, 1, 2, 0, 0, listOf(o(8)))))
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

    /** Lo que debe haber en obj_refs, calculado a mano con la numeración de seq de events y de hooks. */
    private fun expected(): List<List<Long>> {
        var ev = 0L; var hk = 0L
        val out = ArrayList<List<Long>>()
        for (m in msgs()) {
            val seq = when (m) { is AgentMessage.Hook -> ++hk; is AgentMessage.Enter, is AgentMessage.Exit -> ++ev; else -> 0L }
            ObjectIndex.refs(m).forEach { out += listOf(it.hash.toLong(), it.src.toLong(), seq, it.role.toLong()) }
        }
        return out.sortedWith(compareBy({ it[0] }, { it[1] }, { it[2] }, { it[3] }))
    }

    /** Sesión grabada SIN indexador de fondo (determinista): el índice lo construye la prueba. */
    private fun bare(pkg: String): Pair<SessionStore, Long> {
        val s = mk(pkg, false)
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, msgs())
        assertTrue(refs(s, id).isEmpty()); assertFalse(s.sessions().single().objIndexed)
        return s to id
    }

    @Test fun backfillEqualsLiveIndex() {
        val (s, id) = bare("com.oi.eq")
        assertTrue(ObjectIndex.backfill(s, id, 7, isCancelled = { false }) {})
        assertEquals(expected(), refs(s, id))
        assertFalse(s.sessions().single().objIndexed)  // sesión abierta: completo hasta ahora, no definitivo
        s.closeSession(id, 9, 0)
        assertTrue(ObjectIndex.backfill(s, id, 7, isCancelled = { false }) {})
        assertTrue(s.sessions().single().objIndexed)
    }

    @Test fun backfillCancelledThenResumedHasNoDuplicates() {
        val (s, id) = bare("com.oi.res")
        var calls = 0
        assertFalse(ObjectIndex.backfill(s, id, 10, isCancelled = { ++calls > 3 }) {})
        assertTrue(refs(s, id).size in 1 until expected().size)
        assertTrue(ObjectIndex.backfill(s, id, 10, isCancelled = { false }) {})
        assertEquals(expected(), refs(s, id))
    }

    @Test fun indexerCatchesUpAndEnsureIndexedIsComplete() = kotlinx.coroutines.runBlocking {
        val s = mk("com.oi.live")  // indexador de fondo activo
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, msgs())
        s.ensureIndexed(id, 100)  // 100 = último seq de events; los ganchos se indexan todos
        assertEquals(expected(), refs(s, id))
        s.closeSession(id, 9, 0)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!s.sessions().single().objIndexed && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(s.sessions().single().objIndexed)
        assertEquals(expected(), refs(s, id))
    }

    @Test fun setNativeLibsRoundTrip() {
        val s = mk("com.oi.nl")
        val id = s.openSession("1", 1, 1)
        assertEquals(null, s.sessions().single().nativeLibs)
        s.setNativeLibs(id, "[{\"t\":1}]")
        assertEquals("[{\"t\":1}]", s.sessions().single().nativeLibs)
    }

    @Test fun deleteSessionRemovesObjRefs() {
        val (s, id) = bare("com.oi.del")
        ObjectIndex.backfill(s, id, 100, isCancelled = { false }) {}
        assertTrue(refs(s, id).isNotEmpty())
        s.delete(id)
        assertEquals(0L, s.readableDatabase.rawQuery("SELECT COUNT(*) FROM obj_refs", null).use { it.moveToFirst(); it.getLong(0) })
    }

    private fun count(s: SessionStore) =
        s.readableDatabase.rawQuery("SELECT COUNT(*) FROM obj_refs", null).use { it.moveToFirst(); it.getLong(0) }

    private fun bigEnters(n: Int) = (1..n).map { AgentMessage.Enter(it.toLong(), 1, 0, 1, listOf(o(it), o(it + 1))) }

    @Test fun deleteWhileIndexingLeavesNothingAndDoesNotThrow() {
        val s = mk("com.oi.delidx")
        val id = s.openSession("1", 1, 1)
        bigEnters(12_000).chunked(4_000).forEach { s.appendBatch(id, it) }
        s.delete(id)
        Thread.sleep(400)  // un lote del indexador en vuelo no puede dejar filas: FK + candado
        assertTrue(s.sessions().isEmpty()); assertEquals(0L, count(s))
    }

    @Test fun ensureIndexedOnMissingSessionThrowsTyped() {
        val s = mk("com.oi.gone", false)
        assertThrows(SessionDeletedException::class.java) { kotlinx.coroutines.runBlocking { s.ensureIndexed(99, 10) } }
    }

    @Test fun ensureIndexedCancelsMidRunAndResumes() = kotlinx.coroutines.runBlocking {
        val s = mk("com.oi.cancel", false)
        val id = s.openSession("1", 1, 1)
        bigEnters(12_000).chunked(4_000).forEach { s.appendBatch(id, it) }
        lateinit var job: kotlinx.coroutines.Job
        job = launch(kotlinx.coroutines.Dispatchers.Default) { s.ensureIndexed(id, Long.MAX_VALUE) { job.cancel() } }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(count(s) in 1 until 24_000)
        s.ensureIndexed(id, Long.MAX_VALUE)
        assertEquals(24_000L, count(s))
    }

    @Test fun hooksOnlySessionIndexesWithSeqZero() = kotlinx.coroutines.runBlocking {
        val s = mk("com.oi.hk", false)
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.HookDef(1, "net", "x")) + (1..30).map { AgentMessage.Hook(it.toLong(), 1, 1, 0, it.toLong(), listOf(o(it))) })
        s.ensureIndexed(id, 0)
        assertEquals(60L, count(s))
        s.ensureIndexed(id, 500)  // más allá de lo grabado: se recorta, no cuelga ni duplica
        assertEquals(60L, count(s))
    }

    @Test fun processDeathMidIndexResumesAfterReopen() {
        val a = mk("com.oi.death", false)
        val id = a.openSession("1", 1, 1)
        a.appendBatch(id, msgs())
        var calls = 0
        assertFalse(ObjectIndex.backfill(a, id, 10, isCancelled = { ++calls > 3 }) {})
        a.close()
        val b = mk("com.oi.death")
        assertEquals(1, b.closeOrphans(5))  // cierra la sesión huérfana y avisa al indexador
        waitIndexed(b)
        assertEquals(expected(), refs(b, id))
    }

    @Test fun closedUnindexedSessionIsKickedOnOpen() {
        val a = mk("com.oi.mig", false)
        val id = a.openSession("1", 1, 1)
        a.appendBatch(id, msgs()); a.closeSession(id, 5, 0)
        assertFalse(a.sessions().single().objIndexed)
        a.close()
        val b = mk("com.oi.mig")
        b.writableDatabase  // abrir dispara el aviso; sin ensureIndexed ni appendBatch
        waitIndexed(b)
        assertEquals(expected(), refs(b, id))
    }
}
