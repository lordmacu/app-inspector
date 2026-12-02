package com.lordmacu.inspector.analysis

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.AnalysisSchema
import com.lordmacu.inspector.store.SessionDeletedException
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.WriteHold
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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

    /**
     * Opt-in (-Dinspector.perf=true): I3 mide el tiempo REAL de retención de escritura ([WriteHold], `nanoTime` entre
     * `begin` y `end` de cada transacción de fondo), no la latencia de `appendBatch` (que en el host mide sobre todo
     * pausas de GC que detienen todos los hilos). El brazo A indexa (análisis + objetos), el brazo B solo objetos. Como
     * `java.lang.management` no está en el classpath de los tests de Android (no hay `GarbageCollectorMXBean`), se hacen
     * 5 corridas por brazo y se toma la MÍNIMA (la más limpia de GC); se compara `over15ms(A) - over15ms(B)` y se exige
     * un máximo ABSOLUTO ≤ 15 ms (objetivo ≤ 10) en esa corrida, independiente de la carga del host.
     */
    @Test fun recorderNotBlocked() {
        com.lordmacu.inspector.PerfGate.require()
        fun small(base: Long) = (1..100).map { enter(base + it, "valor-${base + it}") }
        fun prepare(withAna: Boolean): Pair<SessionStore, Long> {
            val s = store().also { it.indexAnalysis = withAna }; val id = s.openSession("1", 1, 1)
            for (k in 0 until 10) s.appendBatch(id, (1..20_000).map { enter(k * 20_000L + it, "precarga-${k * 20_000L + it}") })
            for (k in 0 until 30) s.appendBatch(id, small(1_000_000L + k * 100))
            return s to id
        }
        data class Arm(val snap: WriteHold.Snapshot, val mark: Long, val total: Long)
        fun run(withAna: Boolean): Arm {
            val (s, id) = prepare(withAna)
            System.gc(); Thread.sleep(200)
            WriteHold.reset()
            repeat(200) { k -> Thread.sleep(10); s.appendBatch(id, small(2_000_000L + k * 100)) }  // cadencia del grabador
            Thread.sleep(50)  // deja terminar la última pasada de fondo
            val mark = count(s.readableDatabase, "SELECT ana_event_seq FROM sessions WHERE id=$id")
            val total = count(s.readableDatabase, "SELECT event_count FROM sessions WHERE id=$id")
            return Arm(WriteHold.snapshot(), mark, total).also { s.close() }
        }
        val a = (0 until 5).map { run(true) }; val b = (0 until 5).map { run(false) }
        val aMin = a.minBy { it.snap.maxNs }; val bMin = b.minBy { it.snap.maxNs }
        System.err.println(
            "PERF recorderNotBlocked: análisis max ${aMin.snap.maxMs} ms p99 ${aMin.snap.p99Ms} ms over15 ${a.map { it.snap.over15 }} · " +
                "solo objetos max ${bMin.snap.maxMs} ms over15 ${b.map { it.snap.over15 }} · marca ${aMin.mark}/${aMin.total}",
        )
        assertTrue("el indexador de análisis no avanzó (marca ${aMin.mark})", a.any { it.mark > 0 })
        assertTrue("el indexador ya había terminado (${aMin.mark}/${aMin.total}): sin solapamiento", a.any { it.mark < it.total })
        assertTrue("retención máxima del análisis ${aMin.snap.maxMs} ms > 15 ms", aMin.snap.maxNs <= WriteHold.LIMIT_NS)
        val extra = a.minOf { it.snap.over15 } - b.maxOf { it.snap.over15 }
        assertTrue("el análisis agregó $extra lotes > 15 ms sobre la línea base", extra <= 2)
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
        // n conexiones con pedido y sin respuesta (se desalojan las más viejas) y, al final, un intercambio completo
        for (c in 1..n) hooks += Hook(10L + c, 1, 1, 0, c.toLong(), listOf(b(req("/c$c"))))
        hooks += Hook(5000, 1, 1, 0, 9999, listOf(b(req("/final"))))
        hooks += Hook(5001, 1, 2, 1, 9999, listOf(b(resp("{\"v\":\"fx-tras-evict-4417\"}"))))
        s.appendBatch(id, hooks)
        s.closeSession(id, 6000, 0)
        assertEquals(IndexResult.UpToDate, AnalysisIndexer(s, id, chunk = 100).index())
        val db = s.readableDatabase
        assertEquals(1, count(db, "SELECT COUNT(*) FROM net_x WHERE path='/final' AND status=200"))
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx tras evict 4417\"'"))
        assertEquals(count(db, "SELECT COUNT(*) FROM net_x"), count(db, "SELECT COUNT(DISTINCT last_seq) FROM net_x"))
    }

    private val partial = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nparcial".toByteArray()

    @Test fun liveIndexedThenClosedFlushDoesNotCollide() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(
            id,
            netDefs + listOf(
                Hook(10, 1, 1, 0, 6, listOf(b(req("/lento")))), Hook(11, 1, 2, 1, 6, listOf(b(partial))),
                Hook(20, 1, 1, 0, 5, listOf(b(req("/ok")))), Hook(21, 1, 2, 1, 5, listOf(b(resp("{\"t\":\"fx-viva-3302\"}")))),
            ),
        )
        val ix = AnalysisIndexer(s, id, chunk = 2)
        assertEquals(IndexResult.UpToDate, ix.index())  // sesión viva: marcas al día, sin vaciar
        s.closeSession(id, 100, 0)
        assertEquals(IndexResult.UpToDate, ix.index())  // cierre: vacía con seq propios
        val db = s.readableDatabase
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx viva 3302\"'"))
        assertEquals(count(db, "SELECT COUNT(*) FROM net_x"), count(db, "SELECT COUNT(DISTINCT last_seq) FROM net_x"))
        assertTrue(count(db, "SELECT COUNT(*) FROM net_x") >= 1)
    }

    @Test fun tailEventsOnlyBatchFlushDoesNotCollide() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(
            id,
            netDefs + listOf(
                Hook(10, 1, 1, 0, 6, listOf(b(req("/lento")))), Hook(11, 1, 2, 1, 6, listOf(b(partial))),
                Hook(20, 1, 1, 0, 5, listOf(b(req("/ok")))), Hook(21, 1, 2, 1, 5, listOf(b(resp("{\"t\":\"fx-cola-5518\"}")))),
            ) + (1..10).map { enter(100L + it, "evento-$it") },
        )
        s.closeSession(id, 1000, 0)
        assertEquals(IndexResult.UpToDate, AnalysisIndexer(s, id, chunk = 2).index())
        val db = s.readableDatabase
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx cola 5518\"'"))
        assertEquals(10, count(db, "SELECT ana_event_seq FROM sessions"))
        assertEquals(count(db, "SELECT COUNT(*) FROM net_x"), count(db, "SELECT COUNT(DISTINCT last_seq) FROM net_x"))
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
        assertEquals(IndexResult.SessionDeleted, live.index())  // `delete` lo detuvo y guardó el motivo
        var thrownLive = false
        try { live.ensureIndexed() } catch (e: SessionDeletedException) { thrownLive = true }
        assertTrue(thrownLive)
        val fresh = AnalysisIndexer(s, id)
        assertEquals(IndexResult.SessionDeleted, fresh.index())
        var thrown = false
        try { fresh.ensureIndexed() } catch (e: SessionDeletedException) { thrown = true }
        assertTrue(thrown)
        assertNull(ftsSql(s.readableDatabase, id))
    }

    private fun goneTables(db: SQLiteDatabase) = db.rawQuery(
        "SELECT name FROM sqlite_master WHERE name LIKE 'val_fts_gone_%' AND sql LIKE 'CREATE VIRTUAL TABLE%'", null,
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    @Test fun oneInstancePerSession() {
        val s = store(); val id = s.openSession("1", 1, 1)
        assertSame(s.analysisIndexer(id), s.analysisIndexer(id))
        assertNotSame(s.analysisIndexer(id), s.analysisIndexer(s.openSession("2", 1, 1)))
    }

    @Test fun deleteRemovesIndexerFromRegistry() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(enter(1, "abcdef")))
        val ix = s.analysisIndexer(id)
        assertTrue(ix.catchUp())
        s.delete(id)
        assertEquals(IndexResult.SessionDeleted, ix.index())  // la instancia vieja quedó detenida
        assertNotSame(ix, s.analysisIndexer(id))               // el registro la soltó: una nueva al pedirla
    }

    /** El mutex por instancia (una sola por sesión) serializa dos consumidores concurrentes: nada de reset+write en paralelo. */
    @Test fun sharedInstanceSerializes() {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..1000).map { enter(it.toLong(), "valor-$it") })
        val ix = s.analysisIndexer(id)
        val t1 = thread { runBlocking { ix.catchUp() } }
        val t2 = thread { runBlocking { ix.catchUp() } }
        t1.join(); t2.join()
        assertEquals(1000, count(s.readableDatabase, "SELECT COUNT(*) FROM val_fts_${id}_docsize"))  // sin docids duplicados
    }

    /** I1: una sesión CERRADA y completa se suelta del registro al indexarse (acota el mapa); una VIVA queda fijada. */
    @Test fun completeSessionReleasedButLivePinned() = runBlocking {
        val s = store()
        val live = s.openSession("1", 1, 1)
        s.appendBatch(live, listOf(enter(1, "viva")))
        val lix = s.analysisIndexer(live)
        assertTrue(lix.catchUp())
        assertSame(lix, s.analysisIndexer(live))  // viva (no ended): sigue fijada

        val closed = s.openSession("2", 2, 2)
        s.appendBatch(closed, listOf(enter(1, "cerrada")))
        s.closeSession(closed, 100, 0)
        val cix = s.analysisIndexer(closed)
        assertTrue(cix.catchUp())
        assertNotSame(cix, s.analysisIndexer(closed))  // cerrada y completa: soltada del registro
    }

    /** I2: un valor mayor que MAX_BATCH_TEXT se indexa ENTERO (su transacción queda aislada, no se trunca ni se pierde). */
    @Test fun largeDocFullyIndexed() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        val big = "fx-inicio-1122 " + "palabra ".repeat(3000) + "fx-final-7788"  // ~24 KB > MAX_BATCH_TEXT (8 KB)
        s.appendBatch(id, listOf(enter(1, big)))
        assertTrue(s.analysisIndexer(id).catchUp())
        val db = s.readableDatabase
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx inicio 1122\"'"))
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"fx final 7788\"'"))
    }

    /** I2: muchos documentos (distinto docid) que suman mucho más que MAX_BATCH_TEXT se reparten en varias transacciones acotadas. */
    @Test fun manyDocsChunkedAcrossTransactions() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..500).map { enter(it.toLong(), "valor-unico-$it-" + "x".repeat(200)) })  // 500×~215 chars ≫ 8 KB
        assertTrue(s.analysisIndexer(id).catchUp())
        val db = s.readableDatabase
        assertEquals(500, count(db, "SELECT COUNT(*) FROM val_fts_${id}_docsize"))  // todos indexados, sin choques de docid
        assertEquals(1, count(db, "SELECT COUNT(*) FROM val_fts_$id WHERE val_fts_$id MATCH '\"valor unico 250\"'"))
    }

    @Test fun deleteBatchesValFtsViaGoneAndSweeps() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..200).map { enter(it.toLong(), "valor-$it") })
        s.analysisIndexer(id).catchUp()
        assertTrue(ftsSql(s.readableDatabase, id) != null)
        s.delete(id)
        assertNull(ftsSql(s.readableDatabase, id))                       // la FTS se fue
        assertEquals(emptyList<String>(), goneTables(s.readableDatabase))  // y el renombrado se barrió (no quedó val_fts_gone_%)
    }

    @Test fun resetBatchesValFtsViaGoneAndSweeps() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..200).map { enter(it.toLong(), "valor-$it") })
        val ix = s.analysisIndexer(id)
        assertTrue(ix.catchUp())
        s.writableDatabase.execSQL("DROP TABLE val_fts_$id")  // el siguiente lote falla al insertar y fuerza un reset
        s.appendBatch(id, listOf(enter(500, "nuevo")))
        assertTrue(ix.index() is IndexResult.Failed)
        assertEquals(IndexResult.UpToDate, ix.index())  // reconstruye vía reset (renombrar→barrer→FTS fresca)
        assertEquals(emptyList<String>(), goneTables(s.readableDatabase))
    }

    @Test fun onOpenSweepsLeftoverGoneTable() {
        val s = store()
        s.writableDatabase.execSQL("CREATE VIRTUAL TABLE val_fts_gone_777 USING fts4(content=\"\", v)")
        com.lordmacu.inspector.store.AnalysisSchema.sweepGone(s.writableDatabase)
        assertEquals(emptyList<String>(), goneTables(s.readableDatabase))
    }

    @Test fun writeHoldRecordsBackgroundWrites() = runBlocking {
        val s = store(); val id = s.openSession("1", 1, 1)
        s.appendBatch(id, (1..200).map { enter(it.toLong(), "valor-$it") })
        WriteHold.reset()
        s.analysisIndexer(id).catchUp()
        assertTrue("el indexador no registró ninguna retención", WriteHold.snapshot().count > 0)
        val afterIndex = WriteHold.snapshot().count
        s.delete(id)
        assertTrue("el borrado por lotes no registró retención", WriteHold.snapshot().count > afterIndex)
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
