package com.lordmacu.inspector.store

import android.database.sqlite.SQLiteDatabase
import com.lordmacu.inspector.memory.AllocRun
import com.lordmacu.inspector.memory.AllocSiteReal
import com.lordmacu.inspector.memory.HeapHisto
import com.lordmacu.inspector.memory.HeapHistoInfo
import com.lordmacu.inspector.memory.MemoryPersistence
import com.lordmacu.inspector.memory.TextSearch
import com.lordmacu.inspector.memory.TextTarget
import com.lordmacu.inspector.ui.bubble.HeapObj
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * Memoria guardada en la sesión (schema v6). Se guarda CRUDO (nombres ofuscados tal como llegaron); [com.lordmacu.inspector.memory.MemoryRepo]
 * traduce al mostrar. Los ids son únicos en toda la base del paquete (así `histo(store, id)` no necesita la sesión). Cada guardado es una
 * transacción con sentencias compiladas; el llamador (MemoryRepo) ya corre fuera del hilo principal.
 */
class MemoryStore(private val store: SessionStore, private val now: () -> Long = System::currentTimeMillis) : MemoryPersistence {

    /** Una transacción; falla con [SessionDeletedException] si la sesión ya no existe (borrada mientras se guardaba). */
    private inline fun <T> tx(sessionId: Long, f: (SQLiteDatabase) -> T): T {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val alive = db.rawQuery("SELECT 1 FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() }
            if (!alive) throw SessionDeletedException(sessionId)
            return f(db).also { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    }

    private fun nextId(db: SQLiteDatabase, table: String): Long =
        db.rawQuery("SELECT COALESCE(MAX(id),0)+1 FROM $table", null).use { it.moveToFirst(); it.getLong(0) }

    override fun saveHisto(sessionId: Long, h: HeapHisto): Long = tx(sessionId) { db ->
        val id = nextId(db, "heap_histos")
        val seq = db.rawQuery("SELECT COALESCE(MAX(seq),0) FROM events WHERE session_id=?", arrayOf("$sessionId"))
            .use { it.moveToFirst(); it.getLong(0) }
        db.execSQL("INSERT INTO heap_histos(session_id,id,ts,trace_seq,objects,bytes,pause_ns) VALUES(?,?,?,?,?,?,?)", arrayOf<Any>(sessionId, id, h.takenAt, seq, h.objects, h.bytes, h.pauseNs))
        db.compileStatement("INSERT OR REPLACE INTO heap_histo_rows(session_id,histo_id,class_sig,count,bytes) VALUES(?,?,?,?,?)").use { st ->
        for (r in h.rows) {
            st.bindLong(1, sessionId); st.bindLong(2, id); st.bindString(3, r.classSig); st.bindLong(4, r.count); st.bindLong(5, r.bytes)
            st.executeInsert()
        }
        }  // use{}: se cierra también si un bind/insert lanza
        id
    }

    override fun saveObject(sessionId: Long, o: AgentMessage.HeapObject): Long = tx(sessionId) { db ->
        val id = nextId(db, "heap_objects")
        val fs = o.fields.take(255)  // el u8 de ValueCodec.encodeList
        val meta = JSONObject().put("n", JSONArray(fs.map { it.name })).put("t", JSONArray(fs.map { it.type })).toString()
        val args = arrayOf<Any?>(
            sessionId, id, now(), o.handle, o.classSig, o.hash, o.size, if (o.statics) 1 else 0, o.arrayLen, o.from,
            ValueCodec.encodeList(fs.map { it.value }), meta,
        )
        db.execSQL("INSERT INTO heap_objects(session_id,id,ts,handle,class_sig,hash,size,kind,array_len,from_idx,fields,meta) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", args)
        id
    }

    override fun saveTextSearch(sessionId: Long, s: TextSearch): Long = tx(sessionId) { db ->
        val id = nextId(db, "heap_text_searches")
        val mode = if (s.hex) 2 else if (s.ignoreCase) 1 else 0
        db.execSQL(
            "INSERT INTO heap_text_searches(session_id,id,ts,pattern,where_mask,mode,pause_ns,total,truncated) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(sessionId, id, s.takenAt, s.query, s.where.sumOf { it.bit }, mode, s.pauseNs, s.total, if (s.truncated) 1 else 0),
        )
        db.compileStatement("INSERT INTO heap_text_hits(session_id,search_id,idx,handle,class_sig,hash,size,array_len,from_idx,kind,start_off,end_off,excerpt,retainers) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use { st ->
        s.hits.forEachIndexed { i, h ->
            st.bindLong(1, sessionId); st.bindLong(2, id); st.bindLong(3, i.toLong()); st.bindLong(4, h.obj.handle)
            st.bindString(5, h.obj.classSig); st.bindLong(6, h.obj.hash.toLong()); st.bindLong(7, h.obj.size)
            h.obj.arrayLen?.let { st.bindLong(8, it.toLong()) } ?: st.bindNull(8)
            st.bindLong(9, h.obj.from.toLong())
            st.bindLong(10, (if (h.cutBefore) 1L else 0L) or (if (h.cutAfter) 2L else 0L) or (if (h.retainersPartial) 4L else 0L))
            st.bindLong(11, h.start.toLong()); st.bindLong(12, h.end.toLong())
            st.bindBlob(13, ValueCodec.encode(WireValue.Str(h.text.take(MAX_EXCERPT), h.text.length > MAX_EXCERPT)))
            st.bindString(14, retainersJson(h.retainers))
            st.executeInsert()
        }
        }  // use{}: se cierra también si un bind/insert lanza
        id
    }

    override fun saveAllocRun(sessionId: Long, r: AllocRun): Long = tx(sessionId) { db ->
        val id = nextId(db, "alloc_runs")
        db.execSQL(
            "INSERT INTO alloc_runs(session_id,id,start_ts,end_ts,duration_ns,sample_every,total_count,total_bytes,sampled,lost) VALUES(?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(sessionId, id, r.startedAt, r.startedAt + r.durationNs / 1_000_000, r.durationNs, r.sampleEvery, r.totalCount, r.totalBytes, r.sampled, r.lost),
        )
        db.compileStatement("INSERT INTO alloc_rows(session_id,run_id,idx,class_sig,frames,count,bytes) VALUES(?,?,?,?,?,?,?)").use { st ->
        var idx = 0L
        fun row(cls: String, frames: String, count: Long, bytes: Long) {
            st.bindLong(1, sessionId); st.bindLong(2, id); st.bindLong(3, idx++); st.bindString(4, cls); st.bindString(5, frames)
            st.bindLong(6, count); st.bindLong(7, bytes); st.executeInsert()
        }
        r.classes.forEach { row(it.classSig, "", it.count, it.bytes) }
        r.sites.forEach { s -> row(s.classSig, framesJson(s.frames), s.count, s.bytes) }
        }  // use{}: se cierra también si un bind/insert lanza
        id
    }

    companion object {
        private fun retainersJson(l: List<HeapRef>) = JSONArray().also { a ->
            l.forEach { a.put(JSONObject().put("kind", it.kind).put("handle", it.handle).put("class", it.classSig).put("hash", it.hash).put("via", it.via)) }
        }.toString()

        /** Topes al escribir: extracto de texto en caracteres, marcos por sitio (el agente ya acota; esto protege la base). */
        const val MAX_EXCERPT = 4096
        const val MAX_FRAMES = 64

        private fun framesJson(l: List<AllocFrame>) = JSONArray().also { a ->
            l.take(MAX_FRAMES).forEach { a.put(JSONArray().put(it.cls).put(it.method).put(it.line).put(it.pc)) }
        }.toString()

        private fun <T> rows(db: SQLiteDatabase, sql: String, vararg args: Any, f: (android.database.Cursor) -> T): List<T> =
            db.rawQuery(sql, args.map { "$it" }.toTypedArray()).use { c -> buildList { while (c.moveToNext()) add(f(c)) } }

        fun histos(store: SessionStore, sessionId: Long): List<HeapHistoInfo> = rows(
            store.readableDatabase, "SELECT id,ts,pause_ns,objects,bytes FROM heap_histos WHERE session_id=? ORDER BY id", sessionId,
        ) { HeapHistoInfo(it.getLong(0), it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4)) }

        /** Histograma guardado (nombres crudos), filas por bytes descendente. */
        fun histo(store: SessionStore, id: Long): HeapHisto {
            val db = store.readableDatabase
            val i = rows(db, "SELECT id,ts,pause_ns,objects,bytes,session_id FROM heap_histos WHERE id=?", id) {
                HeapHistoInfo(it.getLong(0), it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4)) to it.getLong(5)
            }.firstOrNull() ?: throw NoSuchElementException("histograma $id inexistente")
            val rs = rows(db, "SELECT class_sig,count,bytes FROM heap_histo_rows WHERE session_id=? AND histo_id=? ORDER BY bytes DESC", i.second, id) {
                HistoRow(it.getString(0), it.getLong(1), it.getLong(2))
            }
            return HeapHisto(id, i.first.takenAt, i.first.pauseNs, i.first.objects, i.first.bytes, rs)
        }

        private const val OBJ_COLS = "handle,class_sig,hash,size,array_len,from_idx,kind,fields,meta"

        private fun obj(c: android.database.Cursor, handle: Int = 0): HeapObj {
            val meta = JSONObject(c.getString(handle + 8))
            val vals = ValueCodec.decodeList(c.getBlob(handle + 7))
            val fields = vals.mapIndexed { i, v -> HeapField(meta.getJSONArray("n").getString(i), meta.getJSONArray("t").getString(i), v) }
            return HeapObj(0, c.getLong(handle), c.getString(handle + 1), c.getInt(handle + 2), c.getLong(handle + 3),
                if (c.isNull(handle + 4)) null else c.getInt(handle + 4), c.getInt(handle + 5), fields, c.getInt(handle + 6) == 1)
        }

        /** Objetos y vistas de estáticos vistos en la sesión, en orden de guardado (nombres crudos). */
        fun objects(store: SessionStore, sessionId: Long): List<HeapObj> =
            rows(store.readableDatabase, "SELECT $OBJ_COLS FROM heap_objects WHERE session_id=? ORDER BY id", sessionId) { obj(it) }

        fun allocRuns(store: SessionStore, sessionId: Long): List<AllocRun> {
            val db = store.readableDatabase
            return rows(db, "SELECT id,start_ts,sample_every,duration_ns,total_count,total_bytes,sampled,lost FROM alloc_runs WHERE session_id=? ORDER BY id", sessionId) { c ->
                val id = c.getLong(0)
                val all = rows(db, "SELECT class_sig,frames,count,bytes FROM alloc_rows WHERE session_id=? AND run_id=? ORDER BY idx", sessionId, id) {
                    Triple(it.getString(0), it.getString(1), it.getLong(2) to it.getLong(3))
                }
                AllocRun(
                    id, c.getLong(1), c.getInt(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getLong(6), c.getLong(7),
                    all.filter { it.second.isEmpty() }.map { HistoRow(it.first, it.third.first, it.third.second) },
                    all.filter { it.second.isNotEmpty() }.map { (cls, fr, cb) ->
                        val a = JSONArray(fr)
                        AllocSiteReal(cls, cb.first, cb.second, List(a.length()) { i ->
                            a.getJSONArray(i).let { AllocFrame(it.getString(0), it.getString(1), it.getInt(2), it.getInt(3)) }
                        })
                    },
                )
            }
        }

        fun textSearches(store: SessionStore, sessionId: Long): List<TextSearch> {
            val db = store.readableDatabase
            return rows(db, "SELECT id,ts,pattern,where_mask,mode,pause_ns,total,truncated FROM heap_text_searches WHERE session_id=? ORDER BY id", sessionId) { c ->
                val id = c.getLong(0)
                val hits = rows(db, "SELECT handle,class_sig,hash,size,array_len,from_idx,kind,start_off,end_off,excerpt,retainers FROM heap_text_hits WHERE session_id=? AND search_id=? ORDER BY idx", sessionId, id) { h ->
                    val o = HeapObj(0, h.getLong(0), h.getString(1), h.getInt(2), h.getLong(3), if (h.isNull(4)) null else h.getInt(4), h.getInt(5), emptyList())
                    val flags = h.getInt(6)
                    val ra = JSONArray(h.getString(10))
                    val refs = List(ra.length()) { i ->
                        ra.getJSONObject(i).let { HeapRef(it.getInt("kind"), it.getLong("handle"), it.getString("class"), it.getInt("hash"), it.getString("via")) }
                    }
                    TextHit((ValueCodec.decode(h.getBlob(9)) as WireValue.Str).text, h.getInt(7), h.getInt(8), flags and 1 != 0, flags and 2 != 0, o, refs, flags and 4 != 0)
                }
                val mask = c.getInt(3)
                TextSearch(
                    id, c.getLong(1), c.getString(2), c.getInt(4) == 2, c.getInt(4) == 1, TextTarget.entries.filter { mask and it.bit != 0 }.toSet(),
                    c.getLong(5), c.getLong(6), c.getInt(7) != 0, hits,
                )
            }
        }
    }
}
