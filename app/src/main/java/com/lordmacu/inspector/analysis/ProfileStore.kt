package com.lordmacu.inspector.analysis

import android.database.sqlite.SQLiteStatement
import com.lordmacu.inspector.store.SessionStore

/** Perfil guardado de una sesión CERRADA en las tablas `prof_*` (`sessions.prof_done = 1` al terminar de guardar). */
object ProfileStore {
    private const val CHUNK = 500
    private const val OTHERS_TID = -1   // el nodo "otros" se marca con tid -1 (la tabla no tiene columna propia)

    /** Reemplaza lo guardado por tandas cortas (no retiene la escritura) y pone `prof_done` al final: un corte no deja un perfil a medias. */
    fun save(store: SessionStore, sessionId: Long, p: Profile, jank: List<Jank>) {
        val db = store.writableDatabase
        fun <T> chunked(rows: List<T>, sql: String, bind: (SQLiteStatement, T) -> Unit) {
            for (part in rows.chunked(CHUNK)) {
                db.beginTransaction()
                try {
                    db.compileStatement(sql).use { st -> for (r in part) { st.clearBindings(); st.bindLong(1, sessionId); bind(st, r); st.executeInsert() } }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }
        db.execSQL("UPDATE sessions SET prof_done=0 WHERE id=?", arrayOf<Any>(sessionId))
        for (t in listOf("prof_methods", "prof_nodes", "prof_jank")) db.execSQL("DELETE FROM $t WHERE session_id=?", arrayOf<Any>(sessionId))
        chunked(p.methods.values.toList(), "INSERT INTO prof_methods VALUES(?,?,?,?,?,?,?)") { st, m ->
            st.bindLong(2, m.key); st.bindLong(3, m.calls); st.bindLong(4, m.totalNs); st.bindLong(5, m.selfNs); st.bindLong(6, m.maxNs); st.bindLong(7, m.threw)
        }
        chunked(p.nodes, "INSERT INTO prof_nodes VALUES(?,?,?,?,?,?,?,?)") { st, n ->
            st.bindLong(2, n.id.toLong()); st.bindLong(3, n.parent.toLong()); st.bindLong(4, (if (n.id == p.othersNode) OTHERS_TID else n.tid).toLong())
            st.bindLong(5, n.key); st.bindLong(6, n.calls); st.bindLong(7, n.totalNs); st.bindLong(8, n.selfNs)
        }
        chunked(jank.withIndex().toList(), "INSERT INTO prof_jank VALUES(?,?,?,?,?,?,?)") { st, (i, j) ->
            st.bindLong(2, i.toLong()); st.bindLong(3, j.tid.toLong()); st.bindLong(4, j.startTs); st.bindLong(5, j.endTs)
            st.bindLong(6, j.responsibleKey ?: -1); st.bindLong(7, j.source.toLong())
        }
        db.execSQL("UPDATE sessions SET prof_done=1 WHERE id=?", arrayOf<Any>(sessionId))
    }

    /** null si la sesión no tiene perfil guardado. shortcut: `open`, `framesDropped` y los marcos no se guardan (vuelven vacíos). */
    fun load(store: SessionStore, sessionId: Long): Pair<Profile, List<Jank>>? {
        val db = store.readableDatabase
        val done = db.rawQuery("SELECT prof_done FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() && it.getInt(0) == 1 }
        if (!done) return null
        val methods = db.rawQuery("SELECT key, calls, total_ns, self_ns, max_ns, threw FROM prof_methods WHERE session_id=?", arrayOf("$sessionId")).use { c ->
            buildMap { while (c.moveToNext()) put(c.getLong(0), MethodStat(c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5))) }
        }
        var others: Int? = null
        val nodes = db.rawQuery("SELECT id, parent, tid, key, calls, total_ns, self_ns FROM prof_nodes WHERE session_id=? ORDER BY id", arrayOf("$sessionId")).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val isOthers = c.getInt(2) == OTHERS_TID
                    if (isOthers) others = c.getInt(0)
                    add(CallNode(c.getInt(0), c.getInt(1), if (isOthers) 0 else c.getInt(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getLong(6), false))
                }
            }
        }
        val janks = db.rawQuery("SELECT tid, start_ts, end_ts, key, source FROM prof_jank WHERE session_id=? ORDER BY id", arrayOf("$sessionId")).use { c ->
            buildList { while (c.moveToNext()) add(Jank(c.getInt(0), c.getLong(1), c.getLong(2), c.getLong(3).takeIf { it >= 0 }, c.getInt(4))) }
        }
        return Profile(methods, nodes, others, emptyList()) to janks
    }

    /** Ejecuciones `msg` de la sesión (las que usa el detector de tirones), acotadas. */
    fun msgRuns(store: SessionStore, sessionId: Long, limit: Int = 100_000): List<AsyncEdge> =
        store.readableDatabase.rawQuery(
            "SELECT kind, key, post_tid, post_ts, run_tid, run_start, run_end FROM async_edges WHERE session_id=? AND kind='msg' LIMIT $limit",
            arrayOf("$sessionId"),
        ).use { c ->
            buildList { while (c.moveToNext()) add(AsyncEdge(c.getString(0), c.getLong(1), c.getInt(2), c.getLong(3), c.getInt(4), c.getLong(5), if (c.isNull(6)) null else c.getLong(6))) }
        }
}
