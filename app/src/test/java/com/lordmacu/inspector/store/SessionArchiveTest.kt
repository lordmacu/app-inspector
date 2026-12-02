package com.lordmacu.inspector.store

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class SessionArchiveTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val tmp = File(ctx.cacheDir, "arch").also { it.mkdirs() }
    private fun store(pkg: String) = SessionStore(ctx, pkg).also { it.indexObjects = false }
    private fun shotsDir(pkg: String, id: Long) = File(ctx.filesDir, "shots/$pkg/$id")

    private fun zip(vararg e: Pair<String, ByteArray>): ByteArray {
        val b = ByteArrayOutputStream()
        ZipOutputStream(b).use { z -> for ((n, d) in e) { z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() } }
        return b.toByteArray()
    }

    private fun manifest(format: Int = 1, schema: Int = SessionStore.SCHEMA_VERSION, pkg: String = "com.dst") =
        """{"format":$format,"schema":$schema,"pkg":"$pkg","versionName":"1.0"}""".toByteArray()

    private fun validDb(): ByteArray {
        val src = store("com.dst.src")
        val id = src.openSession("1.0", 1, 100)
        src.closeSession(id, 200, 0)
        val out = ByteArrayOutputStream()
        SessionArchive.export(src, id, shotsDir("x", id), out, tmp)
        src.close()
        return java.util.zip.ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { z ->
            generateSequence { z.nextEntry }.first { it.name == "session.db" }.let { z.readBytes() }
        }
    }

    private fun importBytes(bytes: ByteArray, pkg: String? = null, max: Long = 2L shl 30, dst: SessionStore): ImportResult =
        SessionArchive.import(ByteArrayInputStream(bytes), pkg, tmp, { dst }, ::shotsDir, "x.inspector", max)

    private fun assertRejected(dst: SessionStore, bytes: ByteArray, pkg: String? = null, max: Long = 2L shl 30): ImportException {
        val before = dst.sessions().size
        try { importBytes(bytes, pkg, max, dst); fail("debía rechazarse") } catch (e: ImportException) {
            assertEquals(before, dst.sessions().size)
            assertTrue(e.message!!.isNotBlank())
            return e
        }
        throw AssertionError()
    }

    private fun assertNoWork() = assertTrue(tmp.listFiles()!!.none { it.name.startsWith("imp") || it.name.startsWith("exp") })

    /** session.db con el esquema vigente + [extra] (SQL ya con user_version fijado aparte). */
    private fun customDb(name: String, extra: (SQLiteDatabase) -> Unit): ByteArray {
        val f = File(tmp, name).also { it.delete() }
        SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            SessionStore.createSchema(db)
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at) VALUES(1,'x','1.0',1,1,2)")
            extra(db)
            db.version = SessionStore.SCHEMA_VERSION
        }
        return f.readBytes()
    }

    @Test fun triggerRejected() {
        val db = customDb("trg.db") { it.execSQL("CREATE TRIGGER t AFTER INSERT ON threads BEGIN DELETE FROM threads; END") }
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to db))
        assertNoWork()
    }

    @Test fun viewRejected() {
        val db = customDb("view.db") { it.execSQL("CREATE VIEW v AS SELECT 1") }
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to db))
    }

    @Test fun unknownTableAndExpressionIndexRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to customDb("t1.db") { it.execSQL("CREATE TABLE evil(a)") }))
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to customDb("t2.db") { it.execSQL("CREATE INDEX idx_evil ON threads(name)") }))
    }

    @Test fun twoSessionsRejected() {
        val db = customDb("two.db") { it.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at) VALUES(2,'y','1.0',1,1)") }
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to db))
    }

    @Test fun userVersionMustMatchManifest() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(schema = 4), "session.db" to validDb()))
    }

    @Test fun midCopyFailureRollsBack() {
        val dst = store("com.dst")
        val db = customDb("mid.db") {
            it.execSQL("DROP TABLE events")
            it.execSQL("CREATE TABLE events(session_id INTEGER NOT NULL, seq INTEGER NOT NULL, kind INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, depth INTEGER NOT NULL, key INTEGER NOT NULL, threw INTEGER NOT NULL DEFAULT 0)")
            it.execSQL("INSERT INTO events VALUES(1,1,1,1,1,0,4,0)")
        }
        assertRejected(dst, zip("manifest.json" to manifest(), "session.db" to db))
        assertEquals(0, dst.readableDatabase.rawQuery("SELECT COUNT(*) FROM threads", null).use { it.moveToFirst(); it.getInt(0) })
        assertEquals(0, dst.readableDatabase.rawQuery("SELECT COUNT(*) FROM sessions", null).use { it.moveToFirst(); it.getInt(0) })
    }

    @Test fun duplicatedAndUnlistedEntriesRejected() {
        val d = validDb()
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to d, "extra.txt" to byteArrayOf(1)))
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to d, "shots/a.png" to byteArrayOf(1)))
        assertNoWork()
    }

    @Test fun totalCapAcrossShotsRejected() {
        val d = validDb()
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to d, "shots/1.png" to ByteArray(d.size), "shots/2.png" to ByteArray(d.size)), max = d.size * 2L)
    }

    @Test fun importBlockedWhileRecording() {
        val dst = store("com.dst")
        val e = try {
            SessionArchive.import(ByteArrayInputStream(zip("manifest.json" to manifest(), "session.db" to validDb())), null, tmp, { dst }, ::shotsDir, "x", canImport = { false })
            null
        } catch (e: ImportException) { e }
        assertTrue(e!!.message!!.startsWith("Detén la grabación"))
        assertEquals(0, dst.sessions().size)
    }

    @Test fun zipBombRatioRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to ByteArray(30 shl 20)))
    }

    @Test fun roundTripKeepsEverything() {
        val src = store("com.rt")
        val id = src.openSession("2.5", 7, 1000)
        src.appendBatch(id, (1..5).map { AgentMessage.Enter(it.toLong(), 1, 0, 4, listOf(WireValue.Obj("La;", it))) })
        src.closeSession(id, 2000, 3)
        src.rename(id, "mi sesión")
        val w = src.writableDatabase
        w.execSQL("INSERT INTO hook_defs VALUES(?,1,'net','tls.read')", arrayOf<Any>(id))
        w.execSQL("INSERT INTO hooks VALUES(?,1,1,1,1,0,0,'net',?)", arrayOf<Any>(id, ValueCodec.encodeList(emptyList())))
        w.execSQL("INSERT INTO screens VALUES(?,1,'activity','Main',5,NULL,1,NULL,1,NULL)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO ui_marks VALUES(?,1,1,1,'Button','id','ok','0,0,1,1',1)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO obj_refs VALUES(?,9,0,1,0)", arrayOf<Any>(id))
        w.execSQL("INSERT INTO ui_snapshots VALUES(?,1,1,1,'Main',NULL,'../../x.db')", arrayOf<Any>(id))
        val shots = shotsDir("com.rt", id).also { it.mkdirs() }
        File(shots, "1.png").writeBytes(byteArrayOf(1, 2, 3))
        val out = ByteArrayOutputStream()
        SessionArchive.export(src, id, shots, out, tmp)

        val dst = store("com.rt")  // misma base: la sesión se importa como una nueva
        val r = SessionArchive.import(ByteArrayInputStream(out.toByteArray()), "com.rt", tmp, { dst }, ::shotsDir, "x.inspector")
        assertEquals("com.rt", r.pkg)
        assertTrue(r.sessionId != id)
        val a = dst.sessions().first { it.id == id }
        val b = dst.sessions().first { it.id == r.sessionId }
        assertEquals("x.inspector", b.importedFrom)
        assertEquals(a.name, b.name); assertEquals(a.eventCount, b.eventCount); assertEquals(a.dropped, b.dropped)
        assertEquals(dst.events(id, 0, 100), dst.events(r.sessionId, 0, 100))
        assertEquals(1, dst.hooks(r.sessionId, 0, 10).size)
        assertEquals(1, dst.screens(r.sessionId).size); assertEquals(1, dst.marks(r.sessionId, 0, 10).size)
        fun count(t: String, s: Long) = dst.readableDatabase.rawQuery("SELECT COUNT(*) FROM $t WHERE session_id=?", arrayOf("$s")).use { it.moveToFirst(); it.getInt(0) }
        for (t in listOf("obj_refs", "ui_snapshots", "methods", "threads", "hook_defs")) assertEquals(t, count(t, id), count(t, r.sessionId))
        assertEquals(1, count("obj_refs", r.sessionId))
        assertEquals("wal", dst.readableDatabase.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); it.getString(0) }.lowercase())
        assertEquals("${1}.png", dst.readableDatabase.rawQuery("SELECT png FROM ui_snapshots WHERE session_id=?", arrayOf("${r.sessionId}")).use { it.moveToFirst(); it.getString(0) })
        assertEquals(listOf<Byte>(1, 2, 3), File(shotsDir("com.rt", r.sessionId), "1.png").readBytes().toList())
        assertNoWork()
    }

    @Test fun oldSchemaInsideArchiveIsMigrated() {
        val f = File(tmp, "v4.db").also { it.delete() }
        SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0, event_count INTEGER NOT NULL DEFAULT 0, hook_count INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE methods(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, key INTEGER NOT NULL, class_sig TEXT NOT NULL, name TEXT NOT NULL, sig TEXT NOT NULL, PRIMARY KEY(session_id, key))")
            db.execSQL("CREATE TABLE threads(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, tid INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, tid))")
            db.execSQL("CREATE TABLE events(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, kind INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, depth INTEGER NOT NULL, key INTEGER NOT NULL, threw INTEGER NOT NULL DEFAULT 0, payload BLOB NOT NULL)")
            db.execSQL("CREATE UNIQUE INDEX idx_events_session_seq ON events(session_id, seq)")
            db.execSQL("CREATE TABLE hook_defs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, hook_id INTEGER NOT NULL, category TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, hook_id))")
            db.execSQL("CREATE TABLE hooks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, phase INTEGER NOT NULL, obj_id INTEGER NOT NULL, category TEXT NOT NULL DEFAULT '', payload BLOB NOT NULL)")
            db.execSQL("CREATE TABLE screens(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, id INTEGER NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL, obj_id INTEGER NOT NULL, parent_id INTEGER, start_ts INTEGER NOT NULL, end_ts INTEGER, start_seq INTEGER NOT NULL, end_seq INTEGER, PRIMARY KEY(session_id, id))")
            db.execSQL("CREATE TABLE ui_marks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, ts INTEGER NOT NULL, kind INTEGER NOT NULL, cls TEXT NOT NULL, view_id TEXT NOT NULL, text TEXT NOT NULL, bounds TEXT NOT NULL, trace_seq INTEGER NOT NULL, PRIMARY KEY(session_id, seq))")
            db.execSQL("INSERT INTO sessions VALUES(1,'vieja','1.0',10,100,200,2,2,0)")
            for (seq in 1..2) db.execSQL("INSERT INTO events VALUES(1,?,1,?,1,0,4,0,?)", arrayOf<Any>(seq, seq, ValueCodec.encode(WireValue.Void)))
            db.version = 4
        }
        val dst = store("com.old")
        val r = importBytes(zip("manifest.json" to manifest(schema = 4, pkg = "com.old"), "session.db" to f.readBytes()), "com.old", dst = dst)
        val s = dst.sessions().single()
        assertEquals(r.sessionId, s.id); assertEquals("vieja", s.name); assertEquals(2, dst.events(s.id, 0, 10).size)
        assertEquals("x.inspector", s.importedFrom)
        assertEquals(false, s.objIndexed)
    }

    @Test fun zipSlipRejected() {
        val e = assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "../evil.txt" to byteArrayOf(1)))
        assertTrue(e.message!!.contains("rutas"))
    }

    @Test fun absolutePathRejected() {
        assertRejected(store("com.dst"), zip("/data/evil" to byteArrayOf(1), "manifest.json" to manifest()))
    }

    @Test fun oversizedEntryRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to ByteArray(5000)), max = 1000)
    }

    @Test fun futureFormatRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(format = 2), "session.db" to validDb()))
    }

    @Test fun futureSchemaRejected() {
        val e = assertRejected(store("com.dst"), zip("manifest.json" to manifest(schema = SessionStore.SCHEMA_VERSION + 1), "session.db" to validDb()))
        assertTrue(e.message!!.contains("más nueva"))
    }

    @Test fun invalidPackageRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(pkg = "../etc"), "session.db" to validDb()))
    }

    @Test fun corruptDbRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(), "session.db" to ByteArray(4096) { 7 }))
    }

    @Test fun manifestPkgMismatchRejected() {
        assertRejected(store("com.dst"), zip("manifest.json" to manifest(pkg = "com.dst"), "session.db" to validDb()), pkg = "com.otro")
    }

    @Test fun validArchiveImports() {
        val dst = store("com.dst")
        assertNotNull(importBytes(zip("manifest.json" to manifest(), "session.db" to validDb()), "com.dst", dst = dst))
        assertEquals(1, dst.sessions().size)
    }
}
