package com.lordmacu.inspector.store

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
class SessionArchiveTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val tmp = File(ctx.cacheDir, "arch").also { it.mkdirs() }

    private fun entries(bytes: ByteArray): Map<String, ByteArray> = ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
        buildMap { while (true) { val e = z.nextEntry ?: break; put(e.name, z.readBytes()) } }
    }

    private fun seeded(): Triple<SessionStore, Long, File> {
        val src = SessionStore(ctx, "com.rt").also { it.indexObjects = false }
        val id = src.openSession("2.5", 7, 1000)
        src.appendBatch(id, (1..5).map { AgentMessage.Enter(it.toLong(), 1, 0, 4, listOf(WireValue.Obj("La;", it))) })
        src.closeSession(id, 2000, 3)
        src.rename(id, "mi sesión")
        // una segunda sesión que NO debe viajar
        val other = src.openSession("9.9", 8, 3000)
        src.appendBatch(other, listOf(AgentMessage.Enter(1, 1, 0, 4, emptyList())))
        src.closeSession(other, 4000, 0)
        val w = src.writableDatabase
        w.execSQL("INSERT INTO hook_defs VALUES(?,1,'net','tls.read')", arrayOf<Any>(id))
        w.execSQL("INSERT INTO hooks VALUES(?,1,1,1,1,0,0,'net',?)", arrayOf<Any>(id, ValueCodec.encodeList(emptyList())))
        w.execSQL("INSERT INTO screens VALUES(?,1,'activity','Main',5,NULL,1,NULL,1,NULL)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO ui_marks VALUES(?,1,1,1,'Button','id','ok','0,0,1,1',1)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO obj_refs VALUES(?,9,0,1,0)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO ui_snapshots VALUES(?,1,1,1,'Main',NULL,'1.png')", arrayOf<Any>(id))
        val shots = File(ctx.filesDir, "shots/com.rt/$id").also { it.mkdirs() }
        File(shots, "1.png").writeBytes(byteArrayOf(1, 2, 3))
        return Triple(src, id, shots)
    }

    @Test fun exportHasManifestDbAndShots() {
        val (src, id, shots) = seeded()
        val out = ByteArrayOutputStream()
        SessionArchive.export(src, id, shots, out, tmp)
        val e = entries(out.toByteArray())
        assertEquals(setOf("manifest.json", "session.db", "shots/1.png"), e.keys)
        val m = JSONObject(String(e["manifest.json"]!!))
        assertEquals(SessionArchive.FORMAT, m.getInt("format")); assertEquals("com.rt", m.getString("pkg"))
        assertEquals(SessionStore.SCHEMA_VERSION, m.getInt("schema")); assertEquals("2.5", m.getString("versionName"))
        assertEquals(5L, m.getLong("events")); assertEquals(3L, m.getLong("dropped")); assertEquals("mi sesión", m.getString("name"))
        assertEquals(listOf<Byte>(1, 2, 3), e["shots/1.png"]!!.toList())

        val f = File(tmp, "check.db").also { it.writeBytes(e["session.db"]!!) }
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun count(t: String) = db.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(SessionStore.SCHEMA_VERSION, db.version)
            assertEquals(1, count("sessions")); assertEquals(5, count("events"))
            for (t in listOf("hook_defs", "hooks", "screens", "ui_marks", "obj_refs", "ui_snapshots")) assertEquals(t, 1, count(t))
            assertEquals(1L, db.rawQuery("SELECT MIN(seq) FROM events", null).use { it.moveToFirst(); it.getLong(0) })
            assertEquals(5L, db.rawQuery("SELECT MAX(seq) FROM events", null).use { it.moveToFirst(); it.getLong(0) })
        }
        assertTrue(tmp.listFiles()!!.none { it.name.startsWith("exp") })
    }

    /** Paridad: toda tabla de la base con `session_id` (salvo la FTS por sesión) viaja en el `.inspector`. */
    @Test fun everySessionTableTravels() {
        val db = SessionStore(ctx, "com.parity.arch").also { it.indexObjects = false }.readableDatabase
        val withSession = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            .filter { t -> db.rawQuery("PRAGMA table_info($t)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }.contains("session_id") }
        assertEquals((withSession + "sessions").toSet(), SessionArchive.TABLES.toSet())
    }

    @Test fun v6AndV7TablesTravel() {
        val (src, id, shots) = seeded()
        MemoryStoreTest.seed(src, id)
        val w = src.writableDatabase
        w.execSQL("INSERT INTO captures(session_id,id,ts,tid,hook_id,name,sig,phase,omitted,truncated,flags,summary,copies) VALUES(?,1,5,1,1,'Sesion.iniciar','()LToken;',1,0,0,0,'s',?)", arrayOf<Any>(id, byteArrayOf(1, 2, 3)))
        w.execSQL("INSERT INTO capture_hooks VALUES(?,1,'cap.Sesion.iniciar',448,7)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO capture_text VALUES(?,1,'valor','tk-7f3a')", arrayOf<Any>(id))
        w.execSQL("INSERT INTO net_x VALUES(?,1,5,'GET','https://h/t','h','/t','/t',200,10,20,1,2,3)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO async_edges VALUES(?,'msg',7,1,1,2,2,3)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO prof_methods VALUES(?,4,1,10,10,10,0)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO prof_nodes VALUES(?,1,0,1,4,1,10,10)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO prof_jank VALUES(?,1,1,1,60,4,0)", arrayOf<Any>(id))
        w.execSQL("UPDATE sessions SET ana_event_seq=5, ana_hook_seq=1, prof_done=1 WHERE id=?", arrayOf<Any>(id))
        AnalysisSchema.ensureValFts(w, id)
        val out = ByteArrayOutputStream()
        SessionArchive.export(src, id, shots, out, tmp)
        val e = entries(out.toByteArray())
        assertEquals(SessionStore.SCHEMA_VERSION, JSONObject(String(e["manifest.json"]!!)).getInt("schema"))
        val f = File(tmp, "check7.db").also { it.writeBytes(e["session.db"]!!) }
        val exp = SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY)
        exp.use { db ->
            fun count(t: String) = db.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(1, count("heap_histos")); assertEquals(2, count("heap_histo_rows"))
            assertEquals(2, count("heap_objects")); assertEquals(1, count("heap_objects WHERE kind=1"))
            assertEquals(2, count("alloc_rows")); assertEquals(1, count("heap_text_searches")); assertEquals(1, count("heap_text_hits"))
            val hit = db.rawQuery("SELECT class_sig,start_off,end_off,retainers FROM heap_text_hits", null).use { it.moveToFirst(); listOf(it.getString(0), it.getInt(1), it.getInt(2), it.getString(3)) }
            assertEquals("La/b;", hit[0]); assertEquals(1, hit[1]); assertEquals(8, hit[2]); assertTrue((hit[3] as String).contains("campo e"))
            val fr = db.rawQuery("SELECT frames FROM alloc_rows WHERE frames<>''", null).use { it.moveToFirst(); it.getString(0) }
            assertEquals("""[["Lx;","m",12,7],["Ly;","n",-1,3]]""", fr)
            assertEquals(1, count("captures")); assertEquals(1, count("capture_text WHERE text_lc='tk-7f3a'")); assertEquals(1, count("capture_hooks WHERE omitted=448 AND trimmed=7"))
            for (t in SessionStore.ANA_TABLES) assertEquals(t, 1, count(t))
            // la FTS no viaja: sin marcas de agua (quien abra la copia reindexa); el perfil sí viaja
            assertEquals(0, count("sqlite_master WHERE name LIKE 'val_fts_%'"))
            assertEquals(1, count("sessions WHERE ana_event_seq=0 AND ana_hook_seq=0 AND prof_done=1"))
        }
    }

    @Test fun v8TablesTravel() {
        val (src, id, shots) = seeded()
        InterventionStore.addRule(src, id, 1, InterventionStore.KIND_NET, "{}", 5)
        InterventionStore.addLog(src, id, IvLogRow(1, 5, 1, 3, 1, 9, "servida"))
        InterventionStore.addPark(src, id, IvParkRow(1, 1, 1, "main", 0, 5, 100, 0, "[]", null, null))
        val out = ByteArrayOutputStream()
        SessionArchive.export(src, id, shots, out, tmp)
        val e = entries(out.toByteArray())
        assertEquals(SessionStore.SCHEMA_VERSION, JSONObject(String(e["manifest.json"]!!)).getInt("schema"))
        val f = File(tmp, "check8.db").also { it.writeBytes(e["session.db"]!!) }
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun count(t: String) = db.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) }
            assertEquals(1, count("iv_rules")); assertEquals(1, count("iv_log WHERE detail='servida'")); assertEquals(1, count("iv_parks"))
        }
    }

    @Test fun exportCanBeCancelledAndLeavesNothing() {
        val (src, id, shots) = seeded()
        try {
            SessionArchive.export(src, id, shots, ByteArrayOutputStream(), tmp, cancelled = { true })
            throw AssertionError("debía cancelarse")
        } catch (_: java.util.concurrent.CancellationException) { }
        assertTrue(tmp.listFiles()!!.none { it.name.startsWith("exp") })
    }
}
