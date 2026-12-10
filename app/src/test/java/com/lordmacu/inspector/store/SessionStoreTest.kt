package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun valueCodecRoundTripsAllTags() {
        val all = listOf(
            WireValue.Void, WireValue.Null, WireValue.IntV(-5), WireValue.LongV(1L shl 40),
            WireValue.FloatV(1.5f), WireValue.DoubleV(-2.25), WireValue.BoolV(true), WireValue.CharV('ñ'),
            WireValue.Str("hola ✓", true), WireValue.Str("x", false), WireValue.Obj("Lcom/x/Y;", 77),
            WireValue.Arr("[I", 3, 9),
            WireValue.Boxed("Ljava/lang/Integer;", WireValue.Boxed("La;", WireValue.IntV(1))),
            WireValue.Unreadable,
            WireValue.Bytes(byteArrayOf(0, -1, 0x68, 0x69), false, 4),
            WireValue.Bytes(byteArrayOf(1, 2), true, 70_000),
            WireValue.Bytes(byteArrayOf(3), true, 0xFFFFFFFFL),
            WireValue.Bytes(ByteArray(0), false, 0),
        )
        all.forEach { assertEquals(it, ValueCodec.decode(ValueCodec.encode(it))) }
        assertEquals(all, ValueCodec.decodeList(ValueCodec.encodeList(all)))
    }

    @Test fun encoderMatchesWireReaderForEveryTag() {
        val all = listOf(
            WireValue.Void, WireValue.Null, WireValue.IntV(7), WireValue.LongV(-9L), WireValue.FloatV(0.5f),
            WireValue.DoubleV(3.5), WireValue.BoolV(false), WireValue.CharV('z'), WireValue.Str("é", true),
            WireValue.Obj("Lq;", 1), WireValue.Arr("[B", 2, 3), WireValue.Boxed("Lb;", WireValue.LongV(4)),
            WireValue.Unreadable, WireValue.Bytes("hi".toByteArray(), true, 9),
        )
        all.forEach { v ->
            val b = java.nio.ByteBuffer.wrap(ValueCodec.encode(v)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(v, com.lordmacu.inspector.wire.WireDecoder.value(b))
            assertEquals(0, b.remaining())
        }
    }

    @Test fun goldenIntEncoding() {
        assertArrayEquals(byteArrayOf(2, 5, 0, 0, 0), ValueCodec.encode(WireValue.IntV(5)))
    }

    @Test fun goldenBytesEncoding() {
        assertArrayEquals(
            byteArrayOf(13, 0, 2, 0, 0, 0, 2, 0, 0, 0, 0x68, 0x69),
            ValueCodec.encode(WireValue.Bytes("hi".toByteArray(), false, 2)),
        )
    }

    @Test fun sessionLifecycle() {
        val s = SessionStore(ctx, "com.a")
        val id = s.openSession("1.0", 42, 1000)
        val enter = AgentMessage.Enter(1, 2, 0, 4, listOf(WireValue.IntV(5), WireValue.Str("hi", false)))
        val exit = AgentMessage.Exit(2, 2, 0, 4, false, WireValue.BoolV(true))
        s.appendBatch(id, listOf(
            AgentMessage.MethodDef(4, "Lcom/x/Y;", "m", "()V"),
            AgentMessage.ThreadName(2, "main"),
            enter, exit,
        ))
        val ev = s.events(id, 0, 10)
        assertEquals(listOf(1L, 2L), ev.map { it.seq })
        assertEquals(enter, ev[0].message)
        assertEquals(exit, ev[1].message)
        assertEquals(1, s.events(id, 1, 10).size)
        assertEquals(mapOf(4L to AgentMessage.MethodDef(4, "Lcom/x/Y;", "m", "()V")), s.methods(id))
        assertEquals(mapOf(2 to "main"), s.threads(id))
        s.appendBatch(id, listOf(AgentMessage.Exit(3, 2, 0, 4, true, WireValue.Null)))
        assertEquals(3L, s.events(id, 2, 10).single().seq)

        s.closeSession(id, 2000, 7)
        val info = s.sessions().single()
        assertEquals(2000L, info.endedAt)
        assertEquals(7L, info.dropped)
        assertEquals(3L, info.eventCount)
        assertEquals("1.0", info.versionName)
        assertEquals(42, info.pid)

        s.rename(id, "mi sesión")
        assertEquals("mi sesión", s.sessions().single().name)
        s.delete(id)
        assertTrue(s.sessions().isEmpty())
        assertTrue(s.events(id, 0, 10).isEmpty())
    }

    @Test fun methodsSinceReadsIncrementallyInDiscoveryOrder() {
        val s = SessionStore(ctx, "com.ms")
        val id = s.openSession("1.0", 1, 1000)
        s.appendBatch(id, listOf(
            AgentMessage.MethodDef(10, "La;", "m1", "()V"),
            AgentMessage.MethodDef(20, "Lb;", "m2", "(I)V"),
            AgentMessage.MethodDef(30, "Lc;", "m3", "()Z"),
        ))
        val all = s.methodsSince(id, 0, 100)
        assertEquals(listOf(10L, 20L, 30L), all.map { it.second.key })  // orden de descubrimiento (rowid)
        val cursor = all[0].first                                        // cursor = rowid de la 1ª
        assertEquals(listOf(20L, 30L), s.methodsSince(id, cursor, 100).map { it.second.key })  // solo lo nuevo
        assertTrue(s.methodsSince(id, all.last().first, 100).isEmpty())  // nada nuevo tras la última
        // otra sesión no se mezcla
        val id2 = s.openSession("1.0", 2, 2000)
        s.appendBatch(id2, listOf(AgentMessage.MethodDef(99, "Lz;", "mz", "()V")))
        assertEquals(listOf(10L, 20L, 30L), s.methodsSince(id, 0, 100).map { it.second.key })
    }

    @Test fun methodsSinceCapsAtLimit() {
        val s = SessionStore(ctx, "com.cap")
        val id = s.openSession("1.0", 1, 1000)
        s.appendBatch(id, (1..5).map { AgentMessage.MethodDef(it.toLong(), "L$it;", "m$it", "()V") })
        val page = s.methodsSince(id, 0, 2)
        assertEquals(listOf(1L, 2L), page.map { it.second.key })  // LIMIT en SQL: no materializa las 5
    }

    @Test fun perAppFilesAreSeparate() {
        val a = SessionStore(ctx, "com.a")
        val b = SessionStore(ctx, "com.b")
        a.openSession("1", 1, 1)
        assertEquals(1, a.sessions().size)
        assertTrue(b.sessions().isEmpty())
        assertTrue(ctx.getDatabasePath("com.a.db").exists())
        assertTrue(ctx.getDatabasePath("com.b.db").exists())
    }

    /** DB tal como la dejaba la fase 1 (schema v1): sin event_count e índice no único. */
    private fun buildV1(pkg: String) {
        val f = ctx.getDatabasePath("$pkg.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL(
                "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                    "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0)",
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
            db.execSQL("CREATE INDEX idx_events_session_seq ON events(session_id, seq)")
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped) VALUES(1,'a','1.0',10,100,200,2)")
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped) VALUES(2,'b','1.0',11,300,NULL,0)")
            val voidPayload = ValueCodec.encode(WireValue.Void)
            for (seq in 1..3) {
                db.execSQL(
                    "INSERT INTO events(session_id,seq,kind,ts,tid,depth,key,threw,payload) VALUES(1,?,1,?,1,0,4,0,?)",
                    arrayOf<Any>(seq, seq, voidPayload),
                )
            }
            db.execSQL("INSERT INTO events(session_id,seq,kind,ts,tid,depth,key,threw,payload) VALUES(2,1,1,1,1,0,4,0,?)", arrayOf<Any>(voidPayload))
            db.version = 1
        }
    }

    @Test fun migratesV1DatabaseToV3() {
        buildV1("com.mig")
        val s = SessionStore(ctx, "com.mig")
        val infos = s.sessions().associateBy { it.id }
        assertEquals(3L, infos.getValue(1).eventCount)
        assertEquals(2L, infos.getValue(1).dropped)
        assertEquals(1L, infos.getValue(2).eventCount)
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        assertTrue(s.hookDefs(1).isEmpty()); assertEquals(0L, infos.getValue(1).hookCount)
        // Índice único: un seq repetido ya no entra.
        assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
            s.writableDatabase.execSQL(
                "INSERT INTO events(session_id,seq,kind,ts,tid,depth,key,threw,payload) VALUES(1,3,1,1,1,0,4,0,x'00')",
            )
        }
        // Se sigue escribiendo sobre la DB migrada: seq continúa y event_count se mantiene al día por lote.
        s.appendBatch(1, listOf(AgentMessage.Exit(9, 1, 0, 4, false, WireValue.Void)))
        assertEquals(4L, s.events(1, 3, 10).single().seq)
        assertEquals(4L, s.sessions().single { it.id == 1L }.eventCount)
        // La sesión 2 quedó abierta por un proceso muerto: closeOrphans la cierra (y respeta las vivas).
        assertEquals(0, s.closeOrphans(500, alive = setOf(2L)))
        assertEquals(1, s.closeOrphans(500))
        assertEquals(500L, s.sessions().single { it.id == 2L }.endedAt)
        assertEquals(0, s.closeOrphans(600))
    }

    @Test fun eventCountKeptPerBatchWithoutCountQuery() {
        val s = SessionStore(ctx, "com.cnt")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.ThreadName(1, "main")))
        assertEquals(0L, s.sessions().single().eventCount)
        s.appendBatch(id, List(5) { AgentMessage.Exit(it.toLong(), 1, 0, 4, false, WireValue.Void) })
        assertEquals(5L, s.sessions().single().eventCount)
        assertEquals(null, s.sessions().single().endedAt)
        s.closeSession(id, 9, 0)
        assertEquals(5L, s.sessions().single().eventCount)
    }

    @Test fun unknownEventKindIsSkipped() {
        val s = SessionStore(ctx, "com.kind")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(AgentMessage.Exit(1, 1, 0, 4, false, WireValue.Void)))
        s.writableDatabase.execSQL(
            "INSERT INTO events(session_id,seq,kind,ts,tid,depth,key,threw,payload) VALUES(?,2,7,1,1,0,4,0,x'00')", arrayOf<Any>(id),
        )
        s.appendBatch(id, listOf(AgentMessage.Exit(3, 1, 0, 4, false, WireValue.Void)))
        assertEquals(listOf(1L, 3L), s.events(id, 0, 10).map { it.seq })
    }

    // --- v4: pantallas y marcas ---

    private fun screenDefs() = listOf("activity.resume", "activity.pause").mapIndexed { i, n -> AgentMessage.HookDef(i + 1, "screen", n) }
    private fun act(hookId: Int, ts: Long, h: Int) = AgentMessage.Hook(ts, 1, hookId, 0, 0, listOf(WireValue.Obj("Lx/A$h;", h)))

    /** Review Focus 5: base v3 FINAL de la fase 2 (con category, hook_count e idx_hooks_session_cat_seq) armada a mano. */
    @Test fun migratesV3ToV4WithoutLoss() {
        val f = ctx.getDatabasePath("com.mig3.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL(
                "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                    "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0, " +
                    "event_count INTEGER NOT NULL DEFAULT 0, hook_count INTEGER NOT NULL DEFAULT 0)",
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
            db.execSQL("CREATE UNIQUE INDEX idx_events_session_seq ON events(session_id, seq)")
            db.execSQL(
                "CREATE TABLE hook_defs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "hook_id INTEGER NOT NULL, category TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, hook_id))",
            )
            db.execSQL(
                "CREATE TABLE hooks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, " +
                    "ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, phase INTEGER NOT NULL, " +
                    "obj_id INTEGER NOT NULL, category TEXT NOT NULL DEFAULT '', payload BLOB NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX idx_hooks_session_seq ON hooks(session_id, seq)")
            db.execSQL("CREATE INDEX idx_hooks_session_hook_seq ON hooks(session_id, hook_id, seq)")
            db.execSQL("CREATE INDEX idx_hooks_session_cat_seq ON hooks(session_id, category, seq)")
            db.execSQL("INSERT INTO sessions VALUES(1,'a','1.0',10,100,200,2,2,1)")
            db.execSQL("INSERT INTO methods VALUES(1,4,'La;','m','()V')")
            db.execSQL("INSERT INTO threads VALUES(1,1,'main')")
            val p = ValueCodec.encode(WireValue.Void)
            for (seq in 1..2) db.execSQL("INSERT INTO events VALUES(1,?,1,?,1,0,4,0,?)", arrayOf<Any>(seq, seq, p))
            db.execSQL("INSERT INTO hook_defs VALUES(1,1,'net','tls.read')")
            db.execSQL("INSERT INTO hooks VALUES(1,1,1,1,1,0,0,'net',?)", arrayOf<Any>(ValueCodec.encodeList(emptyList())))
            db.version = 3
        }
        val s = SessionStore(ctx, "com.mig3")
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        val info = s.sessions().single()
        assertEquals(2L, info.eventCount); assertEquals(1L, info.hookCount); assertEquals(2L, info.dropped)
        assertEquals(2, s.events(1, 0, 10).size)
        assertEquals(1, s.hooks(1, 0, 10, "net").size)
        assertEquals(1, s.methods(1).size); assertEquals(1, s.threads(1).size)
        assertTrue(s.screens(1).isEmpty()); assertTrue(s.marks(1, 0, 10).isEmpty())
        // las tablas nuevas funcionan y la sesión vieja sigue aceptando datos
        s.appendBatch(1, screenDefs() + act(1, 5, 1))
        assertEquals(1, s.screens(1).size)
        // reabrir la v4 conserva todo; onOpen repite las tablas sin error
        s.close()
        val again = SessionStore(ctx, "com.mig3")
        assertEquals(1, again.screens(1).size); assertEquals(1, again.hooks(1, 0, 10, "net").size)
    }
    /** Review Focus 4: base v4 final de la fase 3 armada a mano. */
    @Test fun migratesV4ToV5WithoutLoss() {
        val f = ctx.getDatabasePath("com.mig4.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL(
                "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                    "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0, " +
                    "event_count INTEGER NOT NULL DEFAULT 0, hook_count INTEGER NOT NULL DEFAULT 0)",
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
            db.execSQL("CREATE UNIQUE INDEX idx_events_session_seq ON events(session_id, seq)")
            db.execSQL(
                "CREATE TABLE hook_defs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "hook_id INTEGER NOT NULL, category TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, hook_id))",
            )
            db.execSQL(
                "CREATE TABLE hooks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, " +
                    "ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, phase INTEGER NOT NULL, " +
                    "obj_id INTEGER NOT NULL, category TEXT NOT NULL DEFAULT '', payload BLOB NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX idx_hooks_session_seq ON hooks(session_id, seq)")
            db.execSQL("CREATE INDEX idx_hooks_session_hook_seq ON hooks(session_id, hook_id, seq)")
            db.execSQL("CREATE INDEX idx_hooks_session_cat_seq ON hooks(session_id, category, seq)")
            db.execSQL("INSERT INTO sessions VALUES(1,'a','1.0',10,100,200,2,2,1)")
            db.execSQL("INSERT INTO methods VALUES(1,4,'La;','m','()V')")
            db.execSQL("INSERT INTO threads VALUES(1,1,'main')")
            val p = ValueCodec.encode(WireValue.Void)
            for (seq in 1..2) db.execSQL("INSERT INTO events VALUES(1,?,1,?,1,0,4,0,?)", arrayOf<Any>(seq, seq, p))
            db.execSQL("INSERT INTO hook_defs VALUES(1,1,'net','tls.read')")
            db.execSQL("INSERT INTO hooks VALUES(1,1,1,1,1,0,0,'net',?)", arrayOf<Any>(ValueCodec.encodeList(emptyList())))
            db.execSQL(
                "CREATE TABLE screens(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "id INTEGER NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL, obj_id INTEGER NOT NULL, parent_id INTEGER, " +
                    "start_ts INTEGER NOT NULL, end_ts INTEGER, start_seq INTEGER NOT NULL, end_seq INTEGER, PRIMARY KEY(session_id, id))",
            )
            db.execSQL(
                "CREATE TABLE ui_marks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "seq INTEGER NOT NULL, ts INTEGER NOT NULL, kind INTEGER NOT NULL, cls TEXT NOT NULL, view_id TEXT NOT NULL, " +
                    "text TEXT NOT NULL, bounds TEXT NOT NULL, trace_seq INTEGER NOT NULL, PRIMARY KEY(session_id, seq))",
            )
            db.execSQL("INSERT INTO screens VALUES(1,1,'activity','Main',5,NULL,1,NULL,1,NULL)")
            db.execSQL("INSERT INTO ui_marks VALUES(1,1,1,1,'Button','id','ok','0,0,1,1',1)")
            db.version = 4
        }
        val s = SessionStore(ctx, "com.mig4")
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        val info = s.sessions().single()
        assertEquals(2L, info.eventCount); assertEquals(1L, info.hookCount); assertEquals(2L, info.dropped)
        assertEquals(null, info.nativeLibs); assertEquals(null, info.importedFrom); assertFalse(info.objIndexed)
        assertEquals(2, s.events(1, 0, 10).size)
        assertEquals(1, s.hooks(1, 0, 10, "net").size)
        assertEquals(1, s.methods(1).size); assertEquals(1, s.threads(1).size)
        assertEquals(1, s.screens(1).size); assertEquals(1, s.marks(1, 0, 10).size)
        // tablas nuevas presentes y la sesión vieja sigue aceptando datos; reabrir no pierde nada
        s.appendBatch(1, listOf(AgentMessage.Enter(9, 1, 0, 4, listOf(WireValue.Obj("La;", 3)))))
        s.setNativeLibs(1, "[]")
        s.close()
        val again = SessionStore(ctx, "com.mig4")
        assertEquals(3, again.events(1, 0, 10).size)
        assertEquals("[]", again.sessions().single().nativeLibs)
    }


    @Test fun onOpenCreatesV4TablesWhenMissing() {
        val s = SessionStore(ctx, "com.open4")
        s.writableDatabase.execSQL("DROP TABLE screens"); s.writableDatabase.execSQL("DROP TABLE ui_marks")
        s.close()
        val again = SessionStore(ctx, "com.open4")
        assertTrue(again.screens(1).isEmpty()); assertTrue(again.marks(1, 0, 5).isEmpty())
    }

    @Test fun screenHooksWriteSpansWithStartSeq() {
        val s = SessionStore(ctx, "com.scr")
        val id = s.openSession("1", 1, 1)
        // el HOOK_DEF llega en un lote anterior al de los ganchos
        s.appendBatch(id, screenDefs())
        s.appendBatch(
            id,
            listOf(
                AgentMessage.Exit(1, 1, 0, 4, false, WireValue.Void), act(1, 10, 1),
                AgentMessage.Exit(2, 1, 0, 4, false, WireValue.Void), act(2, 20, 1),
            ),
        )
        val sp = s.screens(id).single()
        assertEquals(ScreenKind.ACTIVITY, sp.kind); assertEquals("x.A1", sp.name); assertEquals(1L, sp.objId)
        assertEquals(10L, sp.startTs); assertEquals(1L, sp.startSeq)
        assertEquals(20L, sp.endTs); assertEquals(2L, sp.endSeq)
        // un lote posterior continúa los ids
        s.appendBatch(id, listOf(act(1, 30, 2)))
        assertEquals(listOf(1L, 2L), s.screens(id).map { it.id })
    }

    @Test fun pruneKeepsNewest20RespectsRenamedLiveAndOtherApps() {
        val s = SessionStore(ctx, "com.prune")
        val other = SessionStore(ctx, "com.prune.other")
        val ids = (1..25).map { i -> s.openSession("1", i, i.toLong()).also { s.closeSession(it, 100, 0) } }
        s.rename(ids[0], "importante")  // la más vieja, renombrada: sobrevive
        val live = s.openSession("1", 99, 99)
        val oid = (1..25).map { i -> other.openSession("1", i, i.toLong()).also { other.closeSession(it, 100, 0) } }
        ids.forEach { s.shotsDir(it).apply { mkdirs(); java.io.File(this, "a.png").writeText("x") } }
        s.captureNames[ids[1]] = com.lordmacu.inspector.ui.NameResolver.Raw

        assertEquals(4, s.pruneOldSessions())  // 25 cerradas: 5 por encima de 20, una renombrada
        val left = s.sessions().map { it.id }.toSet()
        assertEquals(setOf(ids[0]) + ids.drop(5) + live, left)
        assertFalse(s.shotsDir(ids[1]).exists()); assertTrue(s.shotsDir(ids[0]).exists())
        assertFalse(s.captureNames.containsKey(ids[1]))
        assertEquals(25, other.sessions().size)
        assertEquals(oid.toSet(), other.sessions().map { it.id }.toSet())
    }

    @Test fun closeSessionClosesOpenSpans() {
        val s = SessionStore(ctx, "com.scr2")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, screenDefs() + AgentMessage.Exit(1, 1, 0, 4, false, WireValue.Void) + act(1, 10, 1))
        s.appendBatch(id, listOf(AgentMessage.Exit(50, 1, 0, 4, false, WireValue.Void)))
        assertEquals(null, s.screens(id).single().endTs)
        s.closeSession(id, 999, 0)
        val sp = s.screens(id).single()
        assertEquals(50L, sp.endTs); assertEquals(2L, sp.endSeq)  // hasta el último evento de la sesión
        // un huérfano (sin tracker vivo) también se cierra
        val id2 = s.openSession("1", 2, 2)
        s.writableDatabase.execSQL("INSERT INTO screens VALUES(?,1,'activity','x.B',5,NULL,40,NULL,0,NULL)", arrayOf<Any>(id2))
        assertEquals(1, s.closeOrphans(500))
        assertEquals(40L, s.screens(id2).single().endTs)
    }

    @Test fun screensReturnsLastNAndReopenedStoreSeedsOpenSpans() {
        val s = SessionStore(ctx, "com.scr3")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, screenDefs() + (1..5).flatMap { listOf(act(1, it * 10L, it), act(2, it * 10L + 5, it)) })
        assertEquals(listOf(4L, 5L), s.screens(id, 2).map { it.id })
        // tracker perdido (reabrir): un resume sin cerrar se reincorpora y el pause lo cierra, sin duplicar
        s.appendBatch(id, listOf(act(1, 100, 9)))
        s.close()
        val again = SessionStore(ctx, "com.scr3")
        again.appendBatch(id, listOf(act(1, 101, 9), act(2, 110, 9)))
        val last = again.screens(id, 1).single()
        assertEquals(6L, last.id); assertEquals(110L, last.endTs)
    }

    @Test fun marksRoundTrip() {
        val s = SessionStore(ctx, "com.mk")
        val id = s.openSession("1", 1, 1)
        s.appendMarks(id, listOf(UiMark(5, 0, "x.Dlg", traceSeq = 3), UiMark(6, 1, "android.widget.Button", "a:id/ok", "OK", "[0,0][5,5]", 4)))
        s.appendMarks(id, listOf(UiMark(7, 2, "T")))
        val all = s.marks(id, 0, 10)
        assertEquals(listOf(1L, 2L, 3L), all.map { it.first })
        assertEquals(UiMark(6, 1, "android.widget.Button", "a:id/ok", "OK", "[0,0][5,5]", 4), all[1].second)
        assertEquals(listOf(3L), s.marks(id, 2, 10).map { it.first })
    }

    @Test fun deleteCascadesScreensAndMarks() {
        val s = SessionStore(ctx, "com.del4")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, screenDefs() + act(1, 10, 1))
        s.appendMarks(id, listOf(UiMark(5, 0, "x")))
        s.delete(id)
        val db = s.readableDatabase
        for (t in listOf("screens", "ui_marks")) {
            assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getLong(0) })
        }
    }

    @Test fun invalidPackageRejected() {
        assertThrows(IllegalArgumentException::class.java) { SessionStore(ctx, "../evil") }
        assertThrows(IllegalArgumentException::class.java) { SessionStore(ctx, "nodots") }
    }

    /** DDL v6 = el vigente sin lo de la v7 (la v7 solo agrega tablas y columnas de `sessions`); v5 = además sin las de memoria. */
    private fun createV6(db: android.database.sqlite.SQLiteDatabase) {
        SessionStore.createSchema(db)
        for (t in SessionStore.ANA_TABLES) db.execSQL("DROP TABLE $t")
        db.execSQL("DROP TABLE sessions")  // sin claves foráneas activas en esta conexión: las hijas no se tocan
        db.execSQL(
            "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0, " +
                "event_count INTEGER NOT NULL DEFAULT 0, hook_count INTEGER NOT NULL DEFAULT 0, " +
                "native_libs TEXT, imported_from TEXT, obj_index INTEGER NOT NULL DEFAULT 0, " +
                "obj_idx_ev INTEGER NOT NULL DEFAULT 0, obj_idx_hk INTEGER NOT NULL DEFAULT 0)",
        )
    }

    private fun shape(db: android.database.sqlite.SQLiteDatabase): Set<String> = buildSet {
        val names = db.rawQuery("SELECT name, type FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%'", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
        for ((n, t) in names) {
            add("$t:$n")
            if (t == "table") db.rawQuery("PRAGMA table_info($n)", null).use { c ->
                while (c.moveToNext()) add("$n.${c.getString(1)}|${c.getString(2)}|${c.getInt(3)}|${c.getString(4)}|${c.getInt(5)}")
            }
        }
    }

    private fun freshShape(): Set<String> {
        val fresh = android.database.sqlite.SQLiteDatabase.create(null)
        SessionStore.createSchema(fresh)
        return shape(fresh).also { fresh.close() }
    }

    private fun count(s: SessionStore, t: String) = s.readableDatabase.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) }

    @Test fun migratesV5ToV7WithoutLoss() {
        val f = ctx.getDatabasePath("com.mig5.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            createV6(db)
            for (t in SessionStore.MEM_TABLES) db.execSQL("DROP TABLE $t")
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped,event_count,hook_count) VALUES(1,'a','1.0',10,100,200,2,2,1)")
            db.execSQL("INSERT INTO methods VALUES(1,4,'La;','m','()V')")
            db.execSQL("INSERT INTO threads VALUES(1,1,'main')")
            val p = ValueCodec.encode(WireValue.Void)
            for (seq in 1..2) db.execSQL("INSERT INTO events VALUES(1,?,1,?,1,0,4,0,?)", arrayOf<Any>(seq, seq, p))
            db.execSQL("INSERT INTO hook_defs VALUES(1,1,'net','tls.read')")
            db.execSQL("INSERT INTO hooks VALUES(1,1,1,1,1,0,0,'net',?)", arrayOf<Any>(ValueCodec.encodeList(emptyList())))
            db.execSQL("INSERT INTO screens VALUES(1,1,'activity','Main',5,NULL,1,NULL,1,NULL)")
            db.execSQL("INSERT INTO obj_refs VALUES(1,9,0,1,0)")
            db.version = 5
        }
        val s = SessionStore(ctx, "com.mig5").also { it.indexObjects = false }
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        assertEquals(freshShape(), shape(s.readableDatabase))
        assertEquals(2, s.events(1, 0, 10).size); assertEquals(1, s.hooks(1, 0, 10, "net").size)
        assertEquals(1, s.methods(1).size); assertEquals(1, s.screens(1).size)
        assertEquals(1, count(s, "obj_refs"))
        for (t in SessionStore.MEM_TABLES + SessionStore.ANA_TABLES) assertEquals(t, 0, count(s, t))
        val cols = s.readableDatabase.rawQuery("PRAGMA table_info(heap_objects)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
        assertTrue("kind" in cols)
        // y se puede guardar memoria en la sesión vieja
        MemoryStore(s).saveHisto(1, com.lordmacu.inspector.memory.HeapHisto(0, 1, 2, 3, 4, emptyList()))
        assertEquals(1, MemoryStore.histos(s, 1).size)
        s.delete(1)
        assertEquals(0, MemoryStore.histos(s, 1).size)
    }

    /** Base v6 de la fase 5 con datos de todas las fases: sube a v8 sin perder nada, se indexa y se borra entera. */
    @Test fun migratesV6ToV7WithoutLoss() {
        val f = ctx.getDatabasePath("com.mig6.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            createV6(db)
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped,event_count,hook_count) VALUES(1,'a','1.0',10,100,200,0,3,1)")
            db.execSQL("INSERT INTO methods VALUES(1,4,'La;','m','()V')")
            db.execSQL("INSERT INTO threads VALUES(1,1,'main')")
            val p = ValueCodec.encode(WireValue.Void)
            for (seq in 1..2) db.execSQL("INSERT INTO events VALUES(1,?,1,?,1,0,4,0,?)", arrayOf<Any>(seq, seq, p))
            db.execSQL("INSERT INTO events VALUES(1,3,0,3,1,0,4,0,?)", arrayOf<Any>(ValueCodec.encodeList(listOf(WireValue.Str("fx-mig-4242", false)))))
            db.execSQL("INSERT INTO hook_defs VALUES(1,1,'net','tls.read')")
            db.execSQL("INSERT INTO hooks VALUES(1,1,1,1,1,0,0,'net',?)", arrayOf<Any>(ValueCodec.encodeList(emptyList())))
            db.execSQL("INSERT INTO screens VALUES(1,1,'activity','Main',5,NULL,1,NULL,1,NULL)")
            db.execSQL("INSERT INTO obj_refs VALUES(1,9,0,1,0)")
            db.execSQL("INSERT INTO heap_histos VALUES(1,1,5,3,10,300,4)")
            db.execSQL("INSERT INTO heap_histo_rows VALUES(1,1,'La;',1,100)")
            db.execSQL("INSERT INTO captures(session_id,id,ts,tid,hook_id,name,sig,phase,copies) VALUES(1,1,5,1,1,'Sesion.iniciar','()V',1,?)", arrayOf<Any>(byteArrayOf(1)))
            db.execSQL("INSERT INTO capture_text VALUES(1,1,'valor','tk-7f3a')")
            db.version = 6
        }
        val s = SessionStore(ctx, "com.mig6").also { it.indexObjects = false }
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        assertEquals(freshShape(), shape(s.readableDatabase))
        assertEquals(3, s.events(1, 0, 10).size); assertEquals(1, s.hooks(1, 0, 10, "net").size)
        assertEquals(1, s.methods(1).size); assertEquals(1, s.threads(1).size); assertEquals(1, s.screens(1).size)
        assertEquals(1, count(s, "obj_refs")); assertEquals(1, count(s, "heap_histos")); assertEquals(1, count(s, "heap_histo_rows"))
        assertEquals(1, count(s, "captures")); assertEquals(1, count(s, "capture_text WHERE text_lc='tk-7f3a'"))
        for (t in SessionStore.ANA_TABLES) assertEquals(t, 0, count(s, t))
        assertEquals(1, count(s, "sessions WHERE ana_event_seq=0 AND ana_hook_seq=0 AND prof_done=0"))
        // el indexador de análisis trabaja sobre la sesión migrada
        kotlinx.coroutines.runBlocking { assertTrue(com.lordmacu.inspector.analysis.AnalysisIndexer(s, 1).catchUp()) }
        assertEquals(1, count(s, "val_fts_1 WHERE val_fts_1 MATCH '\"fx mig 4242\"'"))
        s.writableDatabase.execSQL("INSERT INTO async_edges VALUES(1,'msg',7,1,1,2,2,3)")
        s.writableDatabase.execSQL("INSERT INTO prof_methods VALUES(1,4,1,10,10,10,0)")
        s.delete(1)
        for (t in listOf("sessions", "events", "hooks", "obj_refs") + SessionStore.MEM_TABLES + SessionStore.ANA_TABLES) assertEquals(t, 0, count(s, t))
        assertEquals(0, count(s, "sqlite_master WHERE name='val_fts_1'"))
    }

    @Test fun migratesV8ToV9AddsMethodsIndex() {
        val f = ctx.getDatabasePath("com.mig8.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            SessionStore.createSchema(db)
            db.execSQL("DROP INDEX methods_session")
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped,event_count,hook_count) VALUES(1,'a','1.0',10,100,200,0,0,0)")
            db.execSQL("INSERT INTO methods VALUES(1,4,'La;','m','()V')")
            db.version = 8
        }
        val s = SessionStore(ctx, "com.mig8").also { it.indexObjects = false }
        assertEquals(9, s.readableDatabase.version)
        assertEquals(1, s.methodsSince(1, 0, 10).size)
        assertEquals(1, s.readableDatabase.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE name='methods_session'", null).use { it.moveToFirst(); it.getInt(0) })
    }

    @Test fun migratesV7ToV8WithoutLoss() {
        val f = ctx.getDatabasePath("com.mig7.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            // El DDL v7 = el vigente sin las tablas de intervención (v8 solo agrega tablas).
            SessionStore.createSchema(db)
            for (t in listOf("iv_rules", "iv_log", "iv_parks")) db.execSQL("DROP TABLE $t")
            db.execSQL("INSERT INTO sessions(id,name,version_name,pid,started_at,ended_at,dropped,event_count,hook_count) VALUES(1,'a','1.0',10,100,200,2,2,1)")
            db.execSQL("INSERT INTO methods VALUES(1,4,'La;','m','()V')")
            val p = ValueCodec.encode(WireValue.Void)
            for (seq in 1..2) db.execSQL("INSERT INTO events VALUES(1,?,1,?,1,0,4,0,?)", arrayOf<Any>(seq, seq, p))
            db.execSQL("INSERT INTO hook_defs VALUES(1,1,'net','tls.read')")
            db.execSQL("INSERT INTO hooks VALUES(1,1,1,1,1,0,0,'net',?)", arrayOf<Any>(ValueCodec.encodeList(emptyList())))
            db.execSQL("INSERT INTO screens VALUES(1,1,'activity','Main',5,NULL,1,NULL,1,NULL)")
            db.execSQL("INSERT INTO obj_refs VALUES(1,9,0,1,0)")
            db.execSQL("INSERT INTO heap_histos VALUES(1,1,5,1,10,100,7)")
            db.execSQL("CREATE TABLE val_fts_1(t TEXT)")  // tabla de la fase 6: la migración no la toca
            db.execSQL("INSERT INTO val_fts_1(t) VALUES('hola')")
            db.version = 7
        }
        val s = SessionStore(ctx, "com.mig7").also { it.indexObjects = false }
        assertEquals(SessionStore.SCHEMA_VERSION, s.readableDatabase.version)
        assertEquals(2, s.events(1, 0, 10).size); assertEquals(1, s.hooks(1, 0, 10, "net").size)
        assertEquals(1, s.methods(1).size); assertEquals(1, s.screens(1).size)
        fun count(t: String) = s.readableDatabase.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, count("obj_refs")); assertEquals(1, count("heap_histos")); assertEquals(1, count("val_fts_1"))
        for (t in listOf("iv_rules", "iv_log", "iv_parks")) assertEquals(t, 0, count(t))
        // y se puede registrar intervención en la sesión vieja; borrarla limpia todo
        InterventionStore.addLog(s, 1, IvLogRow(1, 1, 1, 1, 1, 1, "x"))
        assertEquals(1, InterventionStore.log(s, 1, 0, 10).size)
        s.delete(1)
        assertEquals(0, count("iv_log"))
        s.close()
        // idempotente: reabrir no falla ni duplica
        SessionStore(ctx, "com.mig7").also { it.indexObjects = false }.readableDatabase.close()
    }

    /** Guarda para fases futuras: la base migrada desde v4 y la recién creada deben tener el MISMO esquema. */
    @Test fun migratedSchemaEqualsFreshSchema() {
        val f = ctx.getDatabasePath("com.parity.db")
        f.parentFile!!.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL(
                "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                    "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0, " +
                    "event_count INTEGER NOT NULL DEFAULT 0, hook_count INTEGER NOT NULL DEFAULT 0)",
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
            db.execSQL("CREATE UNIQUE INDEX idx_events_session_seq ON events(session_id, seq)")
            db.execSQL(
                "CREATE TABLE hook_defs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "hook_id INTEGER NOT NULL, category TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, hook_id))",
            )
            db.execSQL(
                "CREATE TABLE hooks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, " +
                    "ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, phase INTEGER NOT NULL, " +
                    "obj_id INTEGER NOT NULL, category TEXT NOT NULL DEFAULT '', payload BLOB NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX idx_hooks_session_seq ON hooks(session_id, seq)")
            db.execSQL("CREATE INDEX idx_hooks_session_hook_seq ON hooks(session_id, hook_id, seq)")
            db.execSQL("CREATE INDEX idx_hooks_session_cat_seq ON hooks(session_id, category, seq)")
            db.execSQL(
                "CREATE TABLE screens(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "id INTEGER NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL, obj_id INTEGER NOT NULL, parent_id INTEGER, " +
                    "start_ts INTEGER NOT NULL, end_ts INTEGER, start_seq INTEGER NOT NULL, end_seq INTEGER, PRIMARY KEY(session_id, id))",
            )
            db.execSQL(
                "CREATE TABLE ui_marks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "seq INTEGER NOT NULL, ts INTEGER NOT NULL, kind INTEGER NOT NULL, cls TEXT NOT NULL, view_id TEXT NOT NULL, " +
                    "text TEXT NOT NULL, bounds TEXT NOT NULL, trace_seq INTEGER NOT NULL, PRIMARY KEY(session_id, seq))",
            )
            db.version = 4
        }
        val migrated = SessionStore(ctx, "com.parity").also { it.indexObjects = false }
        val a = shape(migrated.readableDatabase); val b = freshShape()
        assertEquals("solo migrada: ${a - b}; solo nueva: ${b - a}", b, a)
        migrated.close()
    }
}
