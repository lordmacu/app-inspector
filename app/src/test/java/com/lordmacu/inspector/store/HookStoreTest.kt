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
        assertEquals(3, s.readableDatabase.version)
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
}
