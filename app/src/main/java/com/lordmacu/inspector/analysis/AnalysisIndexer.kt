package com.lordmacu.inspector.analysis

import android.database.sqlite.SQLiteDatabase
import com.lordmacu.inspector.net.ChunkReorder
import com.lordmacu.inspector.net.ConnectionAssembler
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.store.AnalysisSchema
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.bubble.NET_REORDER_NS
import com.lordmacu.inspector.ui.bubble.looksLikeTlsRecord
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Avance del indexador: eventos y ganchos indexados frente a los grabados (`events.seq` y `hooks.seq` van aparte). */
data class IndexState(val eventsIndexed: Long = 0, val eventsTotal: Long = 0, val hooksIndexed: Long = 0, val hooksTotal: Long = 0) {
    val upToDate get() = eventsIndexed >= eventsTotal && hooksIndexed >= hooksTotal
}

/**
 * Indexador de análisis de una sesión: por lotes, desde dos marcas de agua (`sessions.ana_event_seq`/`ana_hook_seq`),
 * llena el FTS de valores, `net_x` y `async_edges`. Cada lote se calcula FUERA de la transacción y se escribe en una
 * propia y corta (documentos + filas + marcas de agua juntos: un corte no deja nada a medias), con prioridad baja y
 * cediendo el turno entre lotes para no frenar al grabador.
 *
 * Estado en memoria (ensamblador de red, reordenado, [AsyncPairer]): se conserva entre llamadas de la MISMA instancia.
 * Una instancia nueva con marcas a medias lo perdió, así que reconstruye desde cero (borra lo suyo y reindexa); con la
 * sesión cerrada y las marcas al final no hace nada. Al llegar al final de una sesión CERRADA, en el lote final, se
 * vacían reordenado y ensamblador y se cierra el [AsyncPairer] (`finish`); en una viva solo `drain` por lote.
 * shortcut: un corte justo entre el último lote y ese cierre pierde las conexiones/ejecuciones aún abiertas; reindexar.
 * Los ganchos `net` no entran al FTS como valores (los cubre el intercambio ya decodificado).
 */
class AnalysisIndexer(private val store: SessionStore, private val sessionId: Long, private val chunk: Int = 20_000) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(IndexState())
    val state: StateFlow<IndexState> = _state

    private var started = false
    private var finished = false
    private var assembler = ConnectionAssembler()
    private var reorder = newReorder()
    private val conns = LinkedHashMap<Long, Boolean>(16, 0.75f, true)   // connId -> cifrada (se omite)
    private var pairer = AsyncPairer()
    private var nextNetId = 1L
    private var lastHookSeq = 0L

    private val docs = LinkedHashMap<Long, String>()
    private val netRows = ArrayList<NetRow>()
    private val edges = ArrayList<AsyncEdge>()

    private fun newReorder() = ChunkReorder<HookToNetChunk.Mapped>(NET_REORDER_NS, { it.chunk.ts }, { it.chunk.connId })

    /** true = al día (o sin trabajo posible); false = cancelado o falló (se puede reintentar). */
    suspend fun catchUp(isCancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {}): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val t = Thread.currentThread()
            val old = t.priority
            t.priority = Thread.MIN_PRIORITY
            try { run(isCancelled, progress) } finally { t.priority = old }
        }
    }

    private class Row(val ended: Boolean, val eventTotal: Long, val hookTotal: Long, val eventMark: Long, val hookMark: Long)

    private fun row(db: SQLiteDatabase): Row? = db.rawQuery(
        "SELECT ended_at IS NOT NULL, event_count, hook_count, ana_event_seq, ana_hook_seq FROM sessions WHERE id=?", arrayOf("$sessionId"),
    ).use { c -> if (c.moveToFirst()) Row(c.getInt(0) != 0, c.getLong(1), c.getLong(2), c.getLong(3), c.getLong(4)) else null }

    private suspend fun run(isCancelled: () -> Boolean, progress: (Float) -> Unit): Boolean {
        val db = store.writableDatabase
        try {
            if (!started) {
                AnalysisSchema.upgrade(db)
                val r = row(db) ?: return false
                val complete = r.ended && r.eventMark >= r.eventTotal && r.hookMark >= r.hookTotal
                if ((r.eventMark > 0 || r.hookMark > 0) && !complete) reset(db) else AnalysisSchema.ensureValFts(db, sessionId)
                finished = complete
                started = true
            }
            while (true) {
                if (isCancelled()) return false
                val r = row(db) ?: return false  // sesión borrada
                _state.value = IndexState(r.eventMark, r.eventTotal, r.hookMark, r.hookTotal)
                progress(((r.eventMark + r.hookMark).toFloat() / (r.eventTotal + r.hookTotal).coerceAtLeast(1)).coerceIn(0f, 1f))
                val evs = store.events(sessionId, r.eventMark, chunk)
                val hks = ArrayList<HookRow>()
                var after = r.hookMark
                while (hks.size < chunk) {
                    val page = store.hooks(sessionId, after, minOf(chunk - hks.size, SessionStore.MAX_HOOK_PAGE))
                    if (page.isEmpty()) break
                    hks += page; after = page.last().seq
                }
                val empty = evs.isEmpty() && hks.isEmpty()
                if (empty && (!r.ended || finished)) return true
                var maxTs = Long.MIN_VALUE
                for (e in evs) ValueExtractor.fromEvent(e.seq, e.message).forEach(::addDoc)
                var defs = store.hookDefs(sessionId)
                for (h in hks) {
                    if (h.hook.hookId !in defs) defs = store.hookDefs(sessionId)
                    index(defs[h.hook.hookId], h)
                    lastHookSeq = h.seq
                    if (h.hook.ts > maxTs) maxTs = h.hook.ts
                }
                if (maxTs != Long.MIN_VALUE) edges += pairer.drain(maxTs)
                if (empty) { closeAll(); finished = true }  // sesión cerrada y sin más datos: fin
                write(db, evs.lastOrNull()?.seq ?: r.eventMark, hks.lastOrNull()?.seq ?: r.hookMark)
                yield()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            started = false  // lo calculado en memoria pudo quedar por delante de la base: la próxima vez se reconstruye
            docs.clear(); netRows.clear(); edges.clear()
            return false
        }
    }

    private fun index(def: AgentMessage.HookDef?, r: HookRow) {
        when (def?.category) {
            "async" -> edges += pairer.feed(def, r.hook)
            HookToNetChunk.CATEGORY -> {
                if (HookToNetChunk.conn(r.hook, def) != null) return
                val m = try { HookToNetChunk.map(r.hook, def) } catch (e: Exception) { null } ?: return
                for (x in reorder.offer(m)) assemble(x, r.seq)
            }
            else -> ValueExtractor.fromHook(r.seq, r.hook).forEach(::addDoc)
        }
    }

    private fun assemble(m: HookToNetChunk.Mapped, seq: Long) {
        val c = m.chunk
        val encrypted = conns.getOrPut(c.connId) { !c.tls && !m.datagram && looksLikeTlsRecord(c.bytes) }
        if (conns.size > MAX_CONNS) closeConn(conns.keys.first(), seq)
        if (encrypted) return
        try {
            for (item in assembler.feed(c)) emit(item, seq)
        } catch (e: Exception) {
            runCatching { assembler.close(c.connId) }
            conns.remove(c.connId)
        }
    }

    private fun closeConn(id: Long, seq: Long) {
        val enc = conns.remove(id)
        if (enc == false) try { for (item in assembler.close(id)) emit(item, seq) } catch (e: Exception) { /* conexión rota */ }
    }

    private fun emit(item: NetItem, seq: Long) {
        if (item !is HttpExchange) return
        netRows += NetSummarizer.row(nextNetId++, seq, item)
        ValueExtractor.fromExchange(seq, item).forEach(::addDoc)
    }

    private fun closeAll() {
        for (m in reorder.flush()) assemble(m, lastHookSeq)
        for (id in conns.keys.toList()) closeConn(id, lastHookSeq)
        edges += pairer.finish()
    }

    private fun addDoc(d: ValDoc) { docs.merge(d.docid, d.text) { a, b -> a + "\n" + b } }

    /** Una transacción corta: documentos, filas, traspasos y marcas de agua. */
    private fun write(db: SQLiteDatabase, eventMark: Long, hookMark: Long) {
        val fts = AnalysisSchema.valFts(sessionId)
        db.beginTransaction()
        try {
            db.compileStatement("INSERT INTO $fts(docid, v) VALUES(?,?)").use { st ->
                for ((id, text) in docs) { st.clearBindings(); st.bindLong(1, id); st.bindString(2, text); st.executeInsert() }
            }
            db.compileStatement("INSERT INTO net_x VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use { st ->
                for (n in netRows) {
                    st.clearBindings(); st.bindLong(1, sessionId); st.bindLong(2, n.id); st.bindLong(3, n.connId)
                    st.bindString(4, n.method); st.bindString(5, n.url); st.bindString(6, n.host); st.bindString(7, n.path)
                    st.bindString(8, n.endpoint); st.bindLong(9, n.status.toLong()); st.bindLong(10, n.reqBytes)
                    st.bindLong(11, n.respBytes); st.bindLong(12, n.startTs); st.bindLong(13, n.endTs); st.bindLong(14, n.lastSeq)
                    st.executeInsert()
                }
            }
            db.compileStatement("INSERT INTO async_edges VALUES(?,?,?,?,?,?,?,?)").use { st ->
                for (e in edges) {
                    st.clearBindings(); st.bindLong(1, sessionId); st.bindString(2, e.kind); st.bindLong(3, e.key)
                    st.bindLong(4, e.postTid.toLong()); st.bindLong(5, e.postTs); st.bindLong(6, e.runTid.toLong())
                    st.bindLong(7, e.runStart); if (e.runEnd == null) st.bindNull(8) else st.bindLong(8, e.runEnd)
                    st.executeInsert()
                }
            }
            db.execSQL("UPDATE sessions SET ana_event_seq=?, ana_hook_seq=? WHERE id=?", arrayOf<Any>(eventMark, hookMark, sessionId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        docs.clear(); netRows.clear(); edges.clear()
    }

    /** Vuelve a cero lo de esta sesión (base y memoria). */
    private fun reset(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            AnalysisSchema.dropValFts(db, sessionId)
            db.execSQL("DELETE FROM net_x WHERE session_id=?", arrayOf<Any>(sessionId))
            db.execSQL("DELETE FROM async_edges WHERE session_id=?", arrayOf<Any>(sessionId))
            db.execSQL("UPDATE sessions SET ana_event_seq=0, ana_hook_seq=0 WHERE id=?", arrayOf<Any>(sessionId))
            AnalysisSchema.ensureValFts(db, sessionId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        assembler = ConnectionAssembler(); reorder = newReorder(); conns.clear(); pairer = AsyncPairer()
        nextNetId = 1; lastHookSeq = 0; finished = false
        docs.clear(); netRows.clear(); edges.clear()
    }

    private companion object { const val MAX_CONNS = 256 }
}
