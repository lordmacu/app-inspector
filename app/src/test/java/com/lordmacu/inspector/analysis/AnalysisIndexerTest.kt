package com.lordmacu.inspector.analysis

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.AnalysisSchema
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class AnalysisIndexerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var n = 0
    private fun store() = SessionStore(ctx, "com.test.ix${n++}")
    private fun enter(ts: Long, v: String) = Enter(ts, 1, 0, 1, listOf(WireValue.Str(v, false)))
    private fun count(db: SQLiteDatabase, sql: String) = db.rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }
    private fun ftsSql(db: SQLiteDatabase, id: Long) =
        db.rawQuery("SELECT sql FROM sqlite_master WHERE name='val_fts_$id'", null).use { if (it.moveToFirst()) it.getString(0) else null }

    @After fun reset() { AnalysisSchema.failTokenizerForTest = null }

    @Test fun indexesAndMatches() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(enter(1, "hola"), enter(2, "fx-origen-7731")))
        assertTrue(AnalysisIndexer(s, id).catchUp())
        val hit = s.readableDatabase.rawQuery("SELECT docid FROM val_fts_$id WHERE val_fts_$id MATCH ?", arrayOf("\"fx origen 7731\"")).use {
            buildList { while (it.moveToNext()) add(it.getLong(0)) }
        }
        assertEquals(listOf(ValueExtractor.docid(2, 0, 0)), hit)
    }

    @Test fun netAndAsyncRowsIndexed() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        val req = "GET /items/42 HTTP/1.1\r\nHost: h.test\r\n\r\n".toByteArray()
        val body = "{\"t\":\"fx-red-5521\"}"
        val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray()
        fun b(x: ByteArray) = WireValue.Bytes(x, false, x.size.toLong())
        s.appendBatch(
            id,
            listOf(
                HookDef(1, "net", "tls.write"), HookDef(2, "net", "tls.read"),
                HookDef(3, "async", "async.msg.post"), HookDef(4, "async", "async.msg.run"),
                Hook(10, 1, 1, 0, 5, listOf(b(req))), Hook(20, 1, 2, 1, 5, listOf(b(resp))),
                Hook(30, 1, 3, 0, 0, listOf(WireValue.Obj("Lm;", 7))), Hook(40, 2, 4, 0, 0, listOf(WireValue.Obj("Lm;", 7))),
                Hook(50, 2, 4, 1, 0, emptyList()),
            ),
        )
        s.closeSession(id, 100, 0)
        assertTrue(AnalysisIndexer(s, id).catchUp())
        val db = s.readableDatabase
        assertEquals("GET h.test/items/{n}", db.rawQuery("SELECT endpoint FROM net_x", null).use { it.moveToFirst(); it.getString(0) })
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx red 5521\"'"))
        assertEquals(1, count(db, "SELECT COUNT(*) FROM async_edges WHERE post_tid=1 AND run_tid=2 AND run_end=50"))
    }

    @Test fun cancelResumeNoDuplicates() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..1000).map { enter(it.toLong(), "valor-$it") })
        val ix = AnalysisIndexer(s, id, chunk = 100)
        var calls = 0
        assertFalse(ix.catchUp({ ++calls > 3 }))
        val mid = count(s.readableDatabase, "SELECT ana_event_seq FROM sessions")
        assertTrue(mid in 1..999)
        assertTrue(ix.catchUp())
        val db = s.readableDatabase
        assertEquals(1000, count(db, "SELECT COUNT(*) FROM val_fts_${id}_docsize"))
        assertEquals(1000, count(db, "SELECT ana_event_seq FROM sessions"))
        assertTrue(ix.state.value.upToDate)
        // una instancia nueva (sesión viva, marcas a medias) reconstruye sin duplicar
        s.appendBatch(id, listOf(enter(2000, "mas-datos")))
        assertTrue(AnalysisIndexer(s, id).catchUp())
        assertEquals(1001, count(db, "SELECT COUNT(*) FROM val_fts_${id}_docsize"))
    }

    @Test fun deleteSessionDropsFtsTable() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(enter(1, "abcdef")))
        AnalysisIndexer(s, id).catchUp()
        assertTrue(ftsSql(s.readableDatabase, id) != null)
        s.delete(id)
        assertNull(ftsSql(s.readableDatabase, id))
    }

    @Test fun tokenizerFallbackToSimple() = runBlocking {
        AnalysisSchema.failTokenizerForTest = "unicode61"
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(enter(1, "abcdef")))
        assertTrue(AnalysisIndexer(s, id).catchUp())
        assertTrue(ftsSql(s.readableDatabase, id)!!.contains("simple"))
    }

    /** Opt-in (-Dinspector.perf=true): el grabador no espera al indexador. */
    @Test fun recorderNotBlocked() {
        assumeTrue(System.getProperty("inspector.perf") == "true")
        fun big(n: Int, base: Long) = (1..n).map { enter(base + it, "valor-${base + it}") }
        fun timeAppend(s: SessionStore, id: Long, base: Long): Long {
            val t = System.nanoTime(); s.appendBatch(id, big(20_000, base)); return System.nanoTime() - t
        }
        val a = store(); val ida = a.openSession("1", 1, 1)
        timeAppend(a, ida, 0)  // calentamiento
        val without = timeAppend(a, ida, 100_000)
        val b = store(); val idb = b.openSession("1", 1, 1)
        b.appendBatch(idb, big(200_000, 0))
        val th = thread { runBlocking { AnalysisIndexer(b, idb).catchUp() } }
        val with = timeAppend(b, idb, 300_000)
        th.join()
        System.err.println("PERF recorderNotBlocked: con indexador ${with / 1_000_000} ms, sin ${without / 1_000_000} ms, razón ${with.toDouble() / without}")
        assertTrue("con indexador $with ns vs sin $without ns", with <= without * 1.3)
    }

    private fun b(x: ByteArray) = WireValue.Bytes(x, false, x.size.toLong())
    private fun req(path: String) = "GET $path HTTP/1.1\r\nHost: h.test\r\n\r\n".toByteArray()
    private fun resp(body: String) = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray()
    private val netDefs = listOf(HookDef(1, "net", "tls.write"), HookDef(2, "net", "tls.read"), HookDef(3, "net", "socket.write"))

    @Test fun closeFlushDoesNotCollideWithLastHookExchange() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        // conexión 6: respuesta incompleta (se vacía al cerrar); conexión 5: el ÚLTIMO gancho completa un intercambio
        s.appendBatch(
            id,
            netDefs + listOf(
                Hook(10, 1, 1, 0, 6, listOf(b(req("/lento")))),
                Hook(11, 1, 2, 1, 6, listOf(b("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nparcial".toByteArray()))),
                Hook(20, 1, 1, 0, 5, listOf(b(req("/ok")))),
                Hook(21, 1, 2, 1, 5, listOf(b(resp("{\"t\":\"fx-final-9911\"}")))),
            ),
        )
        s.closeSession(id, 100, 0)
        val ix = AnalysisIndexer(s, id)
        assertEquals(IndexResult.UpToDate, ix.index())
        val db = s.readableDatabase
        assertTrue(count(db, "SELECT COUNT(*) FROM net_x") >= 1)
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx final 9911\"'"))
        assertEquals(IndexResult.UpToDate, AnalysisIndexer(s, id).index())  // reanudar una sesión completa no hace nada
    }

    @Test fun tlsRecordConnectionSkipped() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        val rec = byteArrayOf(0x17, 3, 3, 0, 5, 1, 2, 3, 4, 5)
        s.appendBatch(id, netDefs + Hook(10, 1, 3, 0, 9, listOf(b(rec))) + Hook(11, 1, 3, 0, 9, listOf(b(req("/x")))))
        s.closeSession(id, 100, 0)
        assertEquals(IndexResult.UpToDate, AnalysisIndexer(s, id).index())
        assertEquals(0, count(s.readableDatabase, "SELECT COUNT(*) FROM net_x"))
    }

    @Test fun manyOpenConnectionsAreBounded() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        val n = AnalysisIndexer.MAX_CONNS + 44
        val hooks = ArrayList<com.lordmacu.inspector.wire.AgentMessage>(netDefs)
        for (c in 1..n) hooks += Hook(10L + c, 1, 1, 0, c.toLong(), listOf(b(req("/c$c"))))
        for (c in 1..n) hooks += Hook(1000L + c, 1, 2, 1, c.toLong(), listOf(b(resp("{\"v\":\"valor-$c\"}"))))
        s.appendBatch(id, hooks)
        s.closeSession(id, 5000, 0)
        assertEquals(IndexResult.UpToDate, AnalysisIndexer(s, id, chunk = 100).index())
        val rows = count(s.readableDatabase, "SELECT COUNT(*) FROM net_x")
        assertTrue("filas $rows", rows in 1..n.toLong())
    }

    @Test fun retryAfterInBatchFailureRebuilds() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(enter(1, "primero")))
        val ix = AnalysisIndexer(s, id)
        assertTrue(ix.catchUp())
        s.writableDatabase.execSQL("DROP TABLE val_fts_$id")  // el siguiente lote falla al insertar
        s.appendBatch(id, listOf(enter(2, "segundo")))
        assertTrue(ix.index() is IndexResult.Failed)
        assertEquals(IndexResult.UpToDate, ix.index())
        assertEquals(2, count(s.readableDatabase, "SELECT COUNT(*) FROM val_fts_${id}_docsize"))
    }

    @Test fun asyncRunStillOpenAtFinalBatch() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(
            id,
            listOf(
                HookDef(1, "async", "async.msg.post"), HookDef(2, "async", "async.msg.run"),
                Hook(10, 1, 1, 0, 0, listOf(WireValue.Obj("Lm;", 7))), Hook(20, 2, 2, 0, 0, listOf(WireValue.Obj("Lm;", 7))),
            ),
        )
        s.closeSession(id, 100, 0)
        assertEquals(IndexResult.UpToDate, AnalysisIndexer(s, id).index())
        assertEquals(1, count(s.readableDatabase, "SELECT COUNT(*) FROM async_edges WHERE post_tid=1 AND run_tid=2 AND run_end IS NULL"))
    }

    @Test fun deletedSessionTypedAndNoOrphanTable() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(enter(1, "abcdef")))
        val live = AnalysisIndexer(s, id)
        assertTrue(live.catchUp())
        s.delete(id)
        assertEquals(IndexResult.Cancelled, live.index())  // `delete` lo detuvo
        val fresh = AnalysisIndexer(s, id)
        assertEquals(IndexResult.SessionDeleted, fresh.index())
        var thrown = false
        try { fresh.ensureIndexed() } catch (e: SessionDeletedException) { thrown = true }
        assertTrue(thrown)
        assertNull(ftsSql(s.readableDatabase, id))
    }

    @Test fun ensureIndexedUpToSeqStopsEarly() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..50).map { enter(it.toLong(), "valor-$it") })
        val ix = AnalysisIndexer(s, id, chunk = 10)
        ix.ensureIndexed(uptoEventSeq = 20)
        val mark = count(s.readableDatabase, "SELECT ana_event_seq FROM sessions")
        assertTrue("marca $mark", mark in 20..49)
        ix.ensureIndexed()
        assertEquals(50, count(s.readableDatabase, "SELECT ana_event_seq FROM sessions"))
    }
}
