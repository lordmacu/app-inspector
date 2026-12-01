package com.lordmacu.inspector.store

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HookStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    /** DB de la fase 1 (v1) o de su ola de correcciones (v2: event_count + índice único) con una sesión y 3 eventos. */
    private fun build(pkg: String, version: Int) {
        val f = ctx.getDatabasePath("$pkg.db")
        f.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL(
                "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                    "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0" +
                    (if (version >= 2) ", event_count INTEGER NOT NULL DEFAULT 0" else "") + ")",
            )
            db.execSQL(
                "CREATE TABLE methods(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "key INTEGER NOT NULL, class_sig TEXT NOT NULL, name TEXT NOT NULL, sig TEXT NOT NULL, PRIMARY KEY(session_id, key))",
            )
            db.execSQL(
                "CREATE TABLE threads(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "tid INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, tid))",
            )
            db.execSQL(
                "CREATE TABLE events(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, " +
                    "kind INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, depth INTEGER NOT NULL, key INTEGER NOT NULL, " +
                    "threw INTEGER NOT NULL DEFAULT 0, payload BLOB NOT NULL)",
            )
            db.execSQL(
                (if (version >= 2) "CREATE UNIQUE INDEX" else "CREATE INDEX") + " idx_events_session_seq ON events(session_id, seq)",
            )
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped) VALUES(1,'a','1.0',10,100,200,2)")
            db.execSQL("INSERT INTO methods(session_id,key,class_sig,name,sig) VALUES(1,4,'La;','m','()V')")
            db.execSQL("INSERT INTO threads(session_id,tid,name) VALUES(1,1,'main')")
            val payload = ValueCodec.encode(WireValue.Void)
            for (seq in 1..3) {
                db.execSQL(
                    "INSERT INTO events(session_id,seq,kind,ts,tid,depth,key,threw,payload) VALUES(1,?,1,?,1,0,4,0,?)",
                    arrayOf<Any>(seq, seq, payload),
                )
            }
            if (version >= 2) db.execSQL("UPDATE sessions SET event_count=3")
            db.version = version
        }
    }

    private fun assertMigrated(pkg: String) {
        val s = SessionStore(ctx, pkg)
        val info = s.sessions().single()
        assertEquals(3L, info.eventCount)
        assertEquals(0L, info.hookCount)
        assertEquals(2L, info.dropped)
        assertEquals(listOf(1L, 2L, 3L), s.events(1, 0, 10).map { it.seq })
        assertEquals("m", s.methods(1).getValue(4).name)
        assertEquals("main", s.threads(1).getValue(1))
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        // Las tablas nuevas funcionan sobre la sesión migrada.
        s.appendBatch(
            1,
            listOf(
                AgentMessage.HookDef(1, "net", "tls.read"),
                AgentMessage.Hook(5, 1, 1, 1, 77, listOf(WireValue.Bytes(byteArrayOf(1, 2), false, 2))),
            ),
        )
        assertEquals(1L, s.sessions().single().hookCount)
        assertEquals(3L, s.sessions().single().eventCount)
        assertEquals(1, s.hooks(1, 0, 10).size)
        assertEquals("net", s.hooks(1, 0, 10, "net").single().hook.let { s.hookDefs(1).getValue(it.hookId).category })
        val idx = s.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null)
            .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        assertTrue(idx.toString(), idx.containsAll(setOf("idx_hooks_session_seq", "idx_hooks_session_hook_seq", "idx_hooks_session_cat_seq", "idx_events_session_seq")))
    }

    @Test fun migratesV1WithoutLoss() { build("com.h.v1", 1); assertMigrated("com.h.v1") }

    @Test fun migratesV2WithoutLoss() { build("com.h.v2", 2); assertMigrated("com.h.v2") }

    @Test fun hookRoundTripWithBytes() {
        val s = SessionStore(ctx, "com.h.rt")
        val id = s.openSession("1", 1, 1)
        val h = AgentMessage.Hook(
            9, 3, 2, 1, 1234L,
            listOf(WireValue.Bytes(byteArrayOf(0, -1, 0x41), true, 70_000), WireValue.Str("x", false), WireValue.IntV(3)),
        )
        s.appendBatch(id, listOf(AgentMessage.HookDef(2, "net", "tls.read"), h))
        assertEquals(mapOf(2 to AgentMessage.HookDef(2, "net", "tls.read")), s.hookDefs(id))
        val row = s.hooks(id, 0, 10).single()
        assertEquals(1L, row.seq)
        assertEquals(h, row.hook)
        assertTrue(s.events(id, 0, 10).isEmpty())
    }

    @Test fun categoryFilterAndPaging() {
        val s = SessionStore(ctx, "com.h.cat")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.HookDef(1, "net", "tls.read"), AgentMessage.HookDef(2, "prefs", "put")))
        s.appendBatch(id, (1..6).map { AgentMessage.Hook(it.toLong(), 1, if (it % 2 == 0) 1 else 2, 0, 0, listOf(WireValue.IntV(it))) })
        assertEquals(6, s.hooks(id, 0, 100, null).size)
        assertEquals(listOf(2L, 4L, 6L), s.hooks(id, 0, 100, "net").map { it.seq })
        assertEquals(listOf(1L, 3L, 5L), s.hooks(id, 0, 100, "prefs").map { it.seq })
        assertEquals(listOf(4L, 6L), s.hooks(id, 2, 100, "net").map { it.seq })
        assertEquals(listOf(1L, 2L), s.hooks(id, 0, 2).map { it.seq })
        assertTrue(s.hooks(id, 0, 10, "otra").isEmpty())
        assertEquals(6L, s.sessions().single().hookCount)
    }

    @Test fun seqContinuesAcrossBatchesAndCloseKeepsCount() {
        val s = SessionStore(ctx, "com.h.seq")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.HookDef(1, "log", "d")) + List(3) { AgentMessage.Hook(it.toLong(), 1, 1, 0, 0, emptyList()) })
        s.appendBatch(id, List(2) { AgentMessage.Hook(9, 1, 1, 0, 0, emptyList()) })
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), s.hooks(id, 0, 10).map { it.seq })
        s.closeSession(id, 10, 0)
        assertEquals(5L, s.sessions().single().hookCount)
        s.delete(id)
        assertTrue(s.hooks(id, 0, 10).isEmpty())
        assertTrue(s.hookDefs(id).isEmpty())
    }

    private fun plan(s: SessionStore, sql: String, vararg args: String): List<String> =
        s.readableDatabase.rawQuery("EXPLAIN QUERY PLAN $sql", args).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(c.getColumnCount() - 1)) }
        }

    @Test fun categoryQueryPlanUsesIndexWithoutSortOrFullScan() {
        val s = SessionStore(ctx, "com.h.plan")
        s.openSession("1", 1, 1)
        for (cat in listOf<String?>("net", null)) {
            val w = s.hooksWhere(cat)
            val args = listOfNotNull("1", "0", cat).toTypedArray()
            val plans = listOf(
                plan(s, "SELECT seq, length(payload) FROM ${s.hooksFrom(cat)} WHERE $w ORDER BY seq LIMIT 50", *args),
                plan(s, "SELECT seq, ts, tid, hook_id, phase, obj_id, payload FROM ${s.hooksFrom(cat)} WHERE $w AND seq<=? ORDER BY seq", *(args + "9")),
            )
            for (p in plans) {
                val text = p.joinToString(" | ")
                assertTrue(text, p.none { it.contains("USE TEMP B-TREE") })
                assertTrue(text, p.none { Regex("\\bSCAN (hooks|h)\\b").containsMatchIn(it) })
                assertTrue(text, p.any { it.contains("SEARCH hooks") && it.contains("USING") && it.contains("INDEX") })
                if (cat != null) assertTrue(text, p.any { it.contains("idx_hooks_session_cat_seq") })
            }
        }
    }

    @Test fun categoryFilterWorksWhenDefArrivedInEarlierBatchAndUnknownHookHasNoCategory() {
        val s = SessionStore(ctx, "com.h.late")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.HookDef(1, "net", "tls.read")))
        s.appendBatch(id, listOf(AgentMessage.Hook(1, 1, 1, 0, 0, emptyList()), AgentMessage.Hook(2, 1, 99, 0, 0, emptyList())))
        assertEquals(listOf(1L), s.hooks(id, 0, 10, "net").map { it.seq })
        assertEquals(2, s.hooks(id, 0, 10).size)
    }

    @Test fun pagesAreCappedByLimitAndBytes() {
        val s = SessionStore(ctx, "com.h.page")
        val id = s.openSession("1", 1, 1)
        val big = WireValue.Bytes(ByteArray(64 * 1024), false, 64 * 1024)
        s.appendBatch(id, listOf(AgentMessage.HookDef(1, "net", "x")) + List(100) { AgentMessage.Hook(it.toLong(), 1, 1, 0, 0, listOf(big, big, big)) })
        val page = s.hooks(id, 0, 1_000_000)
        // ~192 KiB por fila: caben 7 en 1,5 MB; nunca más que el tope.
        assertTrue(page.size in 1..SessionStore.MAX_HOOK_PAGE)
        assertTrue("filas=${page.size}", page.size <= 8)
        assertEquals((1L..page.size).toList(), page.map { it.seq })
        // Continuando desde el último seq se recorren todas, sin repetir.
        var after = 0L; var total = 0
        while (true) { val p = s.hooks(id, after, 1000, "net"); if (p.isEmpty()) break; total += p.size; after = p.last().seq }
        assertEquals(100, total)
        assertTrue(s.hooks(id, 0, 0).isEmpty())
    }

    @Test fun hookCountIsRecomputedOnCloseSessionAndCloseOrphans() {
        val s = SessionStore(ctx, "com.h.cnt")
        val a = s.openSession("1", 1, 1)
        val b = s.openSession("1", 2, 2)
        for (id in listOf(a, b)) s.appendBatch(id, List(5) { AgentMessage.Hook(it.toLong(), 1, 1, 0, 0, emptyList()) })
        s.writableDatabase.execSQL("UPDATE sessions SET hook_count=0")
        s.closeSession(a, 10, 0)
        assertEquals(5L, s.sessions().single { it.id == a }.hookCount)
        assertEquals(1, s.closeOrphans(20, alive = setOf(a)))
        assertEquals(5L, s.sessions().single { it.id == b }.hookCount)
    }

    @Test fun failedMigrationRollsBackToOldVersion() {
        for (v in 1..2) {
            val pkg = "com.h.fail$v"
            build(pkg, v)
            val broken = object : SessionStore(ctx, pkg) {
                override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    super.onUpgrade(db, oldVersion, newVersion)
                    throw IllegalStateException("fallo inyectado")
                }
            }
            try { broken.writableDatabase; org.junit.Assert.fail("debía fallar") } catch (_: IllegalStateException) {}
            broken.close()
            SQLiteDatabase.openDatabase(ctx.getDatabasePath("$pkg.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                assertEquals(v, db.version)
                val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null)
                    .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
                assertTrue(tables.toString(), "hooks" !in tables && "hook_defs" !in tables)
                assertEquals(3L, db.rawQuery("SELECT COUNT(*) FROM events", null).use { it.moveToFirst(); it.getLong(0) })
                assertEquals(1L, db.rawQuery("SELECT COUNT(*) FROM sessions", null).use { it.moveToFirst(); it.getLong(0) })
            }
            // Y un reintento normal migra bien.
            assertMigrated(pkg)
        }
    }

    @Test fun reopeningV3KeepsData() {
        val pkg = "com.h.reopen"
        val s = SessionStore(ctx, pkg)
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.HookDef(1, "net", "t"), AgentMessage.Hook(1, 1, 1, 0, 9, listOf(WireValue.IntV(4)))))
        s.close()
        val again = SessionStore(ctx, pkg)
        assertEquals(1L, again.sessions().single().hookCount)
        assertEquals(listOf(WireValue.IntV(4)), again.hooks(id, 0, 10, "net").single().hook.values)
        assertEquals(SessionStore.SCHEMA_VERSION, again.readableDatabase.version)
    }

    @Test fun newerDatabaseIsRejectedWithReadableError() {
        val pkg = "com.h.newer"
        SessionStore(ctx, pkg).also { it.openSession("1", 1, 1); it.writableDatabase.version = SessionStore.SCHEMA_VERSION + 1; it.close() }
        val e = try { SessionStore(ctx, pkg).writableDatabase; null } catch (e: SessionStoreTooNewException) { e }
        assertTrue(e != null)
        assertTrue(e!!.message!!.contains("esta base la creó una versión más nueva del Inspector"))
        val r = SessionStores.tryGet(ctx, pkg)
        assertTrue(r.exceptionOrNull() is SessionStoreTooNewException)
        // La base no se tocó.
        SQLiteDatabase.openDatabase(ctx.getDatabasePath("$pkg.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(SessionStore.SCHEMA_VERSION + 1, db.version)
            assertEquals(1L, db.rawQuery("SELECT COUNT(*) FROM sessions", null).use { it.moveToFirst(); it.getLong(0) })
        }
    }

    /** v3 tal como lo dejó el primer commit de Task 7: hooks sin `category` ni su índice. */
    private fun buildOldV3(pkg: String, version: Int) {
        build(pkg, 2)
        SQLiteDatabase.openDatabase(ctx.getDatabasePath("$pkg.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("ALTER TABLE sessions ADD COLUMN hook_count INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE TABLE hook_defs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, hook_id INTEGER NOT NULL, category TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, hook_id))")
            db.execSQL("CREATE TABLE hooks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, phase INTEGER NOT NULL, obj_id INTEGER NOT NULL, payload BLOB NOT NULL)")
            db.execSQL("CREATE UNIQUE INDEX idx_hooks_session_seq ON hooks(session_id, seq)")
            db.execSQL("INSERT INTO hook_defs VALUES(1,1,'net','tls.read')")
            val p = ValueCodec.encodeList(emptyList())
            db.execSQL("INSERT INTO hooks VALUES(1,1,1,1,1,0,0,?)", arrayOf<Any>(p))
            db.execSQL("INSERT INTO hooks VALUES(1,2,2,1,9,0,0,?)", arrayOf<Any>(p))
            db.execSQL("UPDATE sessions SET hook_count=2")
            db.version = version
        }
    }

    @Test fun selfHealsV3WithoutCategoryColumn() {
        buildOldV3("com.h.heal", 3)
        val s = SessionStore(ctx, "com.h.heal")
        assertEquals(listOf(1L), s.hooks(1, 0, 10, "net").map { it.seq })
        s.appendBatch(1, listOf(AgentMessage.Hook(3, 1, 1, 0, 0, emptyList())))
        assertEquals(listOf(1L, 3L), s.hooks(1, 0, 10, "net").map { it.seq })
        assertEquals(3L, s.sessions().single().hookCount)
        val idx = s.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null)
            .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        assertTrue(idx.toString(), "idx_hooks_session_cat_seq" in idx)
    }

    @Test fun upgradeFromV2WithPreexistingHooksTable() {
        buildOldV3("com.h.pre", 2)
        val s = SessionStore(ctx, "com.h.pre")
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        assertEquals(listOf(1L), s.hooks(1, 0, 10, "net").map { it.seq })
        assertEquals(3L, s.events(1, 0, 10).size.toLong())
    }

    @Test fun hookBeforeItsDefGetsCategoryWhenDefArrives() {
        val s = SessionStore(ctx, "com.h.late2")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.Hook(1, 1, 7, 0, 0, emptyList()), AgentMessage.Hook(2, 1, 7, 0, 0, emptyList())))
        assertTrue(s.hooks(id, 0, 10, "net").isEmpty())
        s.appendBatch(id, listOf(AgentMessage.HookDef(7, "net", "x"), AgentMessage.Hook(3, 1, 7, 0, 0, emptyList())))
        assertEquals(listOf(1L, 2L, 3L), s.hooks(id, 0, 10, "net").map { it.seq })
        // Mismo lote: gancho, def, gancho.
        s.appendBatch(id, listOf(AgentMessage.Hook(4, 1, 8, 0, 0, emptyList()), AgentMessage.HookDef(8, "log", "y"), AgentMessage.Hook(5, 1, 8, 0, 0, emptyList())))
        assertEquals(listOf(4L, 5L), s.hooks(id, 0, 10, "log").map { it.seq })
    }
}
