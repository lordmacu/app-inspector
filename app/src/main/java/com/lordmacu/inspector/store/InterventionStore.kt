package com.lordmacu.inspector.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

data class IvRuleRow(val id: Int, val kind: String, val spec: String, val createdTs: Long, val removedTs: Long?)
data class IvLogRow(val seq: Long, val ts: Long, val tid: Int, val kind: Int, val ruleId: Int, val objId: Long, val detail: String)
data class IvParkRow(
    val parkId: Int, val bpId: Int, val tid: Int, val threadName: String, val reason: Int, val since: Long, val timeoutMs: Int,
    val thisHandle: Long, val frames: String, val resumedTs: Long?, val resumeReason: Int?,
)

/** Lecturas y escrituras de `iv_rules` / `iv_log` / `iv_parks` (v8). Bloqueante: usar fuera del hilo principal. */
object InterventionStore {
    const val KIND_BP = "bp"
    const val KIND_RULE = "rule"
    const val KIND_NET = "net"
    /** `iv_log.kind` propio del Inspector (los del agente son 0..8): deshacer todo. */
    const val LOG_UNDO_ALL = 100
    /** Un hilo detenido siguió (`objId` = parkId; `detail` dice por qué). */
    const val LOG_RESUMED = 101
    /** Permiso cambiado desde la PC (`ruleId` 1 = encendido, 0 = apagado). */
    const val LOG_ALLOW = 102

    fun rules(store: SessionStore, sessionId: Long): List<IvRuleRow> = store.readableDatabase.rawQuery(
        "SELECT id, kind, spec, created_ts, removed_ts FROM iv_rules WHERE session_id=? ORDER BY created_ts, id", arrayOf("$sessionId"),
    ).use { c -> buildList { while (c.moveToNext()) add(IvRuleRow(c.getInt(0), c.getString(1), c.getString(2), c.getLong(3), if (c.isNull(4)) null else c.getLong(4))) } }

    fun log(store: SessionStore, sessionId: Long, afterSeq: Long, limit: Int): List<IvLogRow> = store.readableDatabase.rawQuery(
        "SELECT seq, ts, tid, kind, rule_id, obj_id, detail FROM iv_log WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?",
        arrayOf("$sessionId", "$afterSeq", "${limit.coerceIn(1, 5000)}"),
    ).use { c -> buildList { while (c.moveToNext()) add(IvLogRow(c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5), c.getString(6))) } }

    fun parks(store: SessionStore, sessionId: Long): List<IvParkRow> = store.readableDatabase.rawQuery(
        "SELECT park_id, bp_id, tid, thread_name, reason, since, timeout_ms, this_handle, frames, resumed_ts, resume_reason " +
            "FROM iv_parks WHERE session_id=? ORDER BY since, park_id", arrayOf("$sessionId"),
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(
                IvParkRow(
                    c.getInt(0), c.getInt(1), c.getInt(2), c.getString(3), c.getInt(4), c.getLong(5), c.getInt(6), c.getLong(7),
                    c.getString(8), if (c.isNull(9)) null else c.getLong(9), if (c.isNull(10)) null else c.getInt(10),
                ),
            )
        }
    }

    internal fun maxLogSeq(store: SessionStore, sessionId: Long) = store.maxSeq(sessionId, "iv_log")

    internal fun threadName(store: SessionStore, sessionId: Long, tid: Int): String = store.readableDatabase.rawQuery(
        "SELECT name FROM threads WHERE session_id=? AND tid=?", arrayOf("$sessionId", "$tid"),
    ).use { if (it.moveToFirst()) it.getString(0) else "" }

    internal fun addRule(store: SessionStore, sessionId: Long, id: Int, kind: String, spec: String, ts: Long) {
        val cv = ContentValues().apply { put("session_id", sessionId); put("id", id); put("kind", kind); put("spec", spec); put("created_ts", ts) }
        store.writableDatabase.insertWithOnConflict("iv_rules", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** [id] = null: todas las vigentes de la sesión. */
    internal fun removeRule(store: SessionStore, sessionId: Long, id: Int?, ts: Long) {
        val where = "session_id=? AND removed_ts IS NULL" + (if (id != null) " AND id=?" else "")
        store.writableDatabase.execSQL("UPDATE iv_rules SET removed_ts=? WHERE $where", listOfNotNull<Any>(ts, sessionId, id).toTypedArray())
    }

    internal fun addLog(store: SessionStore, sessionId: Long, row: IvLogRow) {
        val cv = ContentValues().apply {
            put("session_id", sessionId); put("seq", row.seq); put("ts", row.ts); put("tid", row.tid); put("kind", row.kind)
            put("rule_id", row.ruleId); put("obj_id", row.objId); put("detail", row.detail)
        }
        store.writableDatabase.insertOrThrow("iv_log", null, cv)
    }

    /** Varias filas del log en una sola transacción (el grabador las encola para no hacer un commit por golpe de regla). */
    internal fun addLogs(store: SessionStore, sessionId: Long, rows: List<IvLogRow>) {
        val db = store.writableDatabase
        db.beginTransaction()
        try { rows.forEach { addLog(store, sessionId, it) }; db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    internal fun addPark(store: SessionStore, sessionId: Long, r: IvParkRow) {
        val cv = ContentValues().apply {
            put("session_id", sessionId); put("park_id", r.parkId); put("bp_id", r.bpId); put("tid", r.tid); put("thread_name", r.threadName)
            put("reason", r.reason); put("since", r.since); put("timeout_ms", r.timeoutMs); put("this_handle", r.thisHandle); put("frames", r.frames)
        }
        store.writableDatabase.insertWithOnConflict("iv_parks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** [parkId] = null: todos los hilos aún detenidos. */
    internal fun resumePark(store: SessionStore, sessionId: Long, parkId: Int?, reason: Int, ts: Long) {
        store.writableDatabase.execSQL(
            "UPDATE iv_parks SET resumed_ts=?, resume_reason=? WHERE session_id=? AND resumed_ts IS NULL" + (if (parkId != null) " AND park_id=?" else ""),
            listOfNotNull<Any>(ts, reason, sessionId, parkId).toTypedArray(),
        )
    }
}
