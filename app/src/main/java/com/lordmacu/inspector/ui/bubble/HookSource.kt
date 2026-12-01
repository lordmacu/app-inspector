package com.lordmacu.inspector.ui.bubble

import android.util.Log
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.ValueCodec
import com.lordmacu.inspector.wire.AgentMessage

/**
 * Página escaneada de `hooks`. [rows] solo trae las filas pedidas (payload decodificado); [scanned] cuenta TODAS
 * las filas examinadas y [maxSeq] es el mayor `seq` examinado: el cursor avanza hasta ahí aunque ninguna fila
 * coincida (no se reescanea lo ya visto).
 */
internal class ScanPage(val rows: List<HookRow>, val maxSeq: Long, val scanned: Int)

/** Acceso de los feeds a los ganchos de la sesión (separado de [SessionStore] para poder probarlo con un falso). */
internal interface HookSource {
    fun defs(sessionId: Long): Map<Int, AgentMessage.HookDef>
    fun threads(sessionId: Long): Map<Int, String>

    /**
     * Examina hasta [limit] filas con `seq > afterSeq` (todas las categorías). Solo decodifica las de `hook_id` en
     * [fetch] o con `hook_id` no incluido en [known] (definición aún desconocida).
     */
    fun scan(sessionId: Long, afterSeq: Long, limit: Int, fetch: Set<Int>, known: Set<Int>): ScanPage

    fun maxSeq(sessionId: Long): Long

    /** Las últimas [limit] filas con `hook_id` en [fetch] y `seq <= upTo`, en orden ascendente. */
    fun tail(sessionId: Long, limit: Int, fetch: Set<Int>, upTo: Long): List<HookRow>
}

internal class StoreHookSource(private val store: SessionStore) : HookSource {
    override fun defs(sessionId: Long) = store.hookDefs(sessionId)
    override fun threads(sessionId: Long) = store.threads(sessionId)

    private fun ids(s: Set<Int>) = if (s.isEmpty()) "-1" else s.joinToString(",")

    override fun scan(sessionId: Long, afterSeq: Long, limit: Int, fetch: Set<Int>, known: Set<Int>): ScanPage {
        val sql = "SELECT seq, ts, tid, hook_id, phase, obj_id, " +
            "CASE WHEN hook_id IN (${ids(fetch)}) OR hook_id NOT IN (${ids(known)}) THEN payload END " +
            "FROM hooks WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?"
        var max = afterSeq
        var n = 0
        val rows = ArrayList<HookRow>()
        store.readableDatabase.rawQuery(sql, arrayOf("$sessionId", "$afterSeq", "$limit")).use { c ->
            while (c.moveToNext()) {
                n++
                max = c.getLong(0)
                val blob = c.getBlob(6) ?: continue
                decode(c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5), blob)?.let { rows += it }
            }
        }
        return ScanPage(rows, max, n)
    }

    override fun maxSeq(sessionId: Long): Long = store.readableDatabase.rawQuery(
        "SELECT COALESCE(MAX(seq),0) FROM hooks WHERE session_id=?", arrayOf("$sessionId"),
    ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    override fun tail(sessionId: Long, limit: Int, fetch: Set<Int>, upTo: Long): List<HookRow> {
        if (fetch.isEmpty()) return emptyList()
        val sql = "SELECT seq, ts, tid, hook_id, phase, obj_id, payload FROM hooks " +
            "WHERE session_id=? AND hook_id IN (${ids(fetch)}) AND seq<=? ORDER BY seq DESC LIMIT ?"
        val out = ArrayList<HookRow>()
        store.readableDatabase.rawQuery(sql, arrayOf("$sessionId", "$upTo", "$limit")).use { c ->
            while (c.moveToNext()) {
                decode(c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5), c.getBlob(6))
                    ?.let { out += it }
            }
        }
        out.reverse()
        return out
    }

    /** Una fila ilegible se ignora (no tumba el feed). */
    private fun decode(seq: Long, ts: Long, tid: Int, hookId: Int, phase: Int, obj: Long, blob: ByteArray): HookRow? =
        try {
            HookRow(seq, AgentMessage.Hook(ts, tid, hookId, phase, obj, ValueCodec.decodeList(blob)))
        } catch (e: Exception) {
            Log.w("Inspector", "gancho #$seq ilegible", e)
            null
        }
}
