package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.store.SessionStore

/**
 * Del tiempo (`ts`, ns) a un `seq` por búsqueda binaria, sin índices nuevos. `events.seq` y `hooks.seq` son dos
 * secuencias independientes: cada variante consulta su tabla.
 *
 * El `ts` NO es monótono respecto a `seq` (el agente drena por hilo: hasta unos 20 ms de desorden), así que cada
 * cota lleva una holgura [slackNs] (100 ms por defecto, mayor que el desorden esperado):
 *  - `…AtOrBefore(ts)` = primer `seq` con `ts_i >= ts - slack`: todo evento con `ts_i >= ts` tiene `seq >=` el devuelto.
 *  - `…AtOrAfter(ts)`  = primer `seq` con `ts_i > ts + slack`: todo evento con `ts_i <= ts` tiene `seq <=` el devuelto.
 * Así `[AtOrBefore(a), AtOrAfter(b)]` cubre todos los eventos de la ventana `[a, b]` (más algunos de sobra: filtrar por
 * `ts` después). Sesión vacía → 0; si ningún evento cumple, el último `seq`.
 *
 * Complejidad: O(log n) consultas indexadas por `(session_id, seq)` por cota (n = filas de la sesión).
 */
object SeqTime {
    const val DEFAULT_SLACK_NS = 100_000_000L

    /** Primera fila con `seq >= s`: (seq, ts), o null. */
    fun interface Probe { fun at(s: Long): Pair<Long, Long>? }

    /** Búsqueda binaria pura: primer `seq` en `[minSeq, maxSeq]` cuyo `ts` cumple [pred]; `maxSeq + 1` si ninguno. */
    fun firstSeq(minSeq: Long, maxSeq: Long, probe: Probe, pred: (Long) -> Boolean): Long {
        var lo = minSeq
        var hi = maxSeq + 1
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            val row = probe.at(mid)
            if (row == null) hi = mid
            else if (pred(row.second)) hi = mid
            else lo = row.first + 1
        }
        return lo
    }

    fun eventSeqAtOrBefore(store: SessionStore, sessionId: Long, ts: Long, slackNs: Long = DEFAULT_SLACK_NS): Long =
        before(store, sessionId, "events", "", ts, slackNs)

    fun eventSeqAtOrAfter(store: SessionStore, sessionId: Long, ts: Long, slackNs: Long = DEFAULT_SLACK_NS): Long =
        after(store, sessionId, "events", "", ts, slackNs)

    fun hookSeqAtOrBefore(store: SessionStore, sessionId: Long, ts: Long, slackNs: Long = DEFAULT_SLACK_NS): Long =
        before(store, sessionId, "hooks", " INDEXED BY idx_hooks_session_seq", ts, slackNs)

    fun hookSeqAtOrAfter(store: SessionStore, sessionId: Long, ts: Long, slackNs: Long = DEFAULT_SLACK_NS): Long =
        after(store, sessionId, "hooks", " INDEXED BY idx_hooks_session_seq", ts, slackNs)

    /** Cotas sobre una secuencia ya leída (para pruebas y para ventanas en memoria): mismas reglas que las del almacén. */
    fun boundBefore(minSeq: Long, maxSeq: Long, probe: Probe, ts: Long, slackNs: Long): Long =
        if (maxSeq < minSeq) 0 else minOf(firstSeq(minSeq, maxSeq, probe) { it >= ts - slackNs }, maxSeq)

    fun boundAfter(minSeq: Long, maxSeq: Long, probe: Probe, ts: Long, slackNs: Long): Long =
        if (maxSeq < minSeq) 0 else minOf(firstSeq(minSeq, maxSeq, probe) { it > ts + slackNs }, maxSeq)

    private fun before(store: SessionStore, id: Long, table: String, hint: String, ts: Long, slack: Long): Long =
        withRange(store, id, table, hint) { lo, hi, probe -> boundBefore(lo, hi, probe, ts, slack) }

    private fun after(store: SessionStore, id: Long, table: String, hint: String, ts: Long, slack: Long): Long =
        withRange(store, id, table, hint) { lo, hi, probe -> boundAfter(lo, hi, probe, ts, slack) }

    private inline fun withRange(store: SessionStore, id: Long, table: String, hint: String, f: (Long, Long, Probe) -> Long): Long {
        val db = store.readableDatabase
        val range = db.rawQuery("SELECT MIN(seq), MAX(seq) FROM $table$hint WHERE session_id=?", arrayOf("$id")).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) to it.getLong(1) else null
        } ?: return 0
        val probe = Probe { s ->
            db.rawQuery("SELECT seq, ts FROM $table$hint WHERE session_id=? AND seq>=? ORDER BY seq LIMIT 1", arrayOf("$id", "$s")).use {
                if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
            }
        }
        return f(range.first, range.second, probe)
    }
}
