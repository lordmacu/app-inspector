package com.lordmacu.inspector.store

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.yield

/** Filtro de la traza sobre toda la sesión: texto (clase/método, real u ofuscado), hilos y tramo de `seq`. */
data class TraceQuery(val text: String? = null, val tids: Set<Int> = emptySet(), val seqRange: LongRange? = null) {
    val isEmpty get() = text.isNullOrBlank() && tids.isEmpty() && seqRange == null
}

object TraceSearch {
    private const val BLOCK = 2_000

    /** Claves de `methods` cuyo nombre contiene el texto; null = sin filtro de texto. */
    fun keysMatching(store: SessionStore, sessionId: Long, q: TraceQuery, d: Deobfuscator?): Set<Long>? {
        val t = q.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val keys = HashSet<Long>()
        // instr y no LIKE: `_` y `%` del texto no son comodines.
        store.readableDatabase.rawQuery(
            "SELECT key FROM methods WHERE session_id=? AND (instr(lower(class_sig), lower(?)) > 0 OR instr(lower(name), lower(?)) > 0)",
            arrayOf("$sessionId", t, t),
        ).use { while (it.moveToNext()) keys.add(it.getLong(0)) }
        if (d != null) {
            val cand = d.obfCandidates(t)
            if (cand.classSigs.isNotEmpty() || cand.methods.isNotEmpty()) {
                for (m in store.methods(sessionId).values) {
                    if (m.classSig in cand.classSigs || (m.classSig to m.name) in cand.methods) keys.add(m.key)
                }
            }
        }
        return keys
    }

    /** Eventos con `seq > afterSeq` que cumplen [q]; hilo y rango en SQL, `key` en Kotlin (sin `IN` de miles de claves). */
    suspend fun page(store: SessionStore, sessionId: Long, q: TraceQuery, keys: Set<Long>?, afterSeq: Long, limit: Int): List<EventRow> {
        val out = ArrayList<EventRow>()
        var cursor = maxOf(afterSeq, (q.seqRange?.first ?: 1L) - 1)
        val last = q.seqRange?.last ?: Long.MAX_VALUE
        val sql = "SELECT seq, kind, ts, tid, depth, key, threw, payload FROM events WHERE session_id=? AND seq>? AND seq<=?" +
            (if (q.tids.isEmpty()) "" else " AND tid IN (${q.tids.joinToString(",")})") + " ORDER BY seq LIMIT $BLOCK"
        while (out.size < limit && cursor < last) {
            var n = 0
            store.readableDatabase.rawQuery(sql, arrayOf("$sessionId", "$cursor", "$last")).use { c ->
                while (c.moveToNext() && out.size < limit) {
                    n++; cursor = c.getLong(0)
                    val key = c.getLong(5)
                    if (keys != null && key !in keys) continue
                    val ts = c.getLong(2); val tid = c.getInt(3); val depth = c.getInt(4)
                    val msg = when (c.getInt(1)) {
                        SessionStore.KIND_ENTER -> AgentMessage.Enter(ts, tid, depth, key, ValueCodec.decodeList(c.getBlob(7)))
                        SessionStore.KIND_EXIT -> AgentMessage.Exit(ts, tid, depth, key, c.getInt(6) != 0, ValueCodec.decode(c.getBlob(7)))
                        else -> null
                    } ?: continue
                    out.add(EventRow(c.getLong(0), msg))
                }
            }
            if (n < BLOCK) break
            yield()  // punto de cancelación entre bloques
        }
        return out
    }
}
