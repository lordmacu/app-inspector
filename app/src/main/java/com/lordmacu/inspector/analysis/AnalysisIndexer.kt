package com.lordmacu.inspector.analysis

import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.lordmacu.inspector.net.ChunkReorder
import com.lordmacu.inspector.net.ConnectionAssembler
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.store.AnalysisSchema
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.SessionDeletedException
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.WriteHold
import com.lordmacu.inspector.ui.bubble.NET_REORDER_NS
import com.lordmacu.inspector.ui.bubble.looksLikeTlsRecord
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as lockWith

/** Avance del indexador: eventos y ganchos indexados frente a los grabados (`events.seq` y `hooks.seq` van aparte). */
data class IndexState(val eventsIndexed: Long = 0, val eventsTotal: Long = 0, val hooksIndexed: Long = 0, val hooksTotal: Long = 0) {
    val upToDate get() = eventsIndexed >= eventsTotal && hooksIndexed >= hooksTotal
}

/** Resultado tipado de una pasada del indexador. */
sealed interface IndexResult {
    data object UpToDate : IndexResult
    data object Cancelled : IndexResult
    data object SessionDeleted : IndexResult
    data class Failed(val error: Throwable) : IndexResult
}

class IndexFailedException(cause: Throwable) : RuntimeException("falló el indexado de análisis: ${cause.message}", cause)

/** Un solo hilo propio con prioridad mínima: el indexado no compite con el grabador ni con la UI (un `yield()` en un pool la perdería). */
internal object AnalysisDispatcher {
    val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "inspector-analysis").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }.asCoroutineDispatcher()
}

/**
 * Indexador de análisis de una sesión: por sublotes, desde dos marcas de agua (`sessions.ana_event_seq`/`ana_hook_seq`),
 * llena el FTS de valores, `net_x` y `async_edges`. Cada sublote (≤ [chunk] eventos y ≤ [chunk] ganchos, y unos
 * [MAX_BATCH_TEXT] caracteres de texto) se calcula FUERA de la transacción y se escribe en una propia y corta
 * (documentos + filas + marcas de agua juntos: un corte no deja nada a medias), en un hilo propio de prioridad mínima y
 * cediendo el turno entre sublotes.
 *
 * Estado en memoria (ensamblador de red, reordenado, [AsyncPairer]): se conserva entre llamadas de la MISMA instancia.
 * Toda instancia nueva, o una que falló, reconstruye desde cero (borra lo suyo y reindexa) salvo que la sesión esté
 * cerrada y las marcas ya al final. El último sublote de una sesión CERRADA vacía reordenado y ensamblador y cierra el
 * [AsyncPairer] (`finish`) en la MISMA transacción (documentos mezclados por docid: sin choques); en una viva solo `drain`.
 * shortcut: una instancia NUEVA sobre una sesión cerrada con las marcas ya al final da por hecho el cierre; si la anterior
 * (viva) dejó conexiones abiertas sin vaciar, esas filas faltan hasta reindexar (borrar `ana_*` o `AnalysisSchema` reset).
 * Convención de cierre: los intercambios que salen del vaciado final llevan un `seq` de cierre PROPIO (> el mayor `hooks.seq`) en su docid
 * y en `net_x.last_seq`; quien consuma `net_x` o esos docids NO debe tratarlo como el `seq` de un gancho real.
 * Los ganchos `net` no entran al FTS como valores (los cubre el intercambio ya decodificado).
 * `SessionStore.delete`/`close` llaman a [stop]; la fila de la sesión se revisa dentro de cada transacción de escritura.
 */
class AnalysisIndexer(private val store: SessionStore, val sessionId: Long, private val chunk: Int = 100) {
    private val mutex = Mutex()
    private val ioLock = ReentrantLock()
    @Volatile private var stopped = false
    @Volatile private var stoppedByDelete = false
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
    private var closeSeq = -1L   // >= 0 solo durante el vaciado final

    private val docs = LinkedHashMap<Long, String>()
    private var docBytes = 0
    private val netRows = ArrayList<NetRow>()
    private val edges = ArrayList<AsyncEdge>()

    private fun newReorder() = ChunkReorder<HookToNetChunk.Mapped>(NET_REORDER_NS, { it.chunk.ts }, { it.chunk.connId })

    /** Detiene el indexador (sesión borrada o base cerrada): espera a la escritura en curso y no deja otra. */
    fun stop(deleted: Boolean = false) {
        stoppedByDelete = stoppedByDelete || deleted
        stopped = true
        ioLock.lockWith { }
    }

    /** true = al día; false = cancelado, sesión borrada o fallo (ver [index] para distinguirlos). */
    suspend fun catchUp(isCancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {}): Boolean =
        index(isCancelled, progress) == IndexResult.UpToDate

    /**
     * Para consumidores (valor, toques, perfil...): deja indexado hasta los `seq` pedidos (por defecto, todo lo grabado).
     * Cancelable con la corrutina o con [isCancelled] (lanza `CancellationException`); [SessionDeletedException] si la
     * sesión se borró; [IndexFailedException] si falló de verdad (ya queda en el log).
     */
    suspend fun ensureIndexed(
        uptoEventSeq: Long = Long.MAX_VALUE, uptoHookSeq: Long = Long.MAX_VALUE,
        isCancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {},
    ) {
        when (val r = index(isCancelled, progress, uptoEventSeq, uptoHookSeq)) {
            IndexResult.UpToDate -> Unit
            IndexResult.Cancelled -> throw CancellationException("indexado cancelado")
            IndexResult.SessionDeleted -> throw SessionDeletedException(sessionId)
            is IndexResult.Failed -> throw IndexFailedException(r.error)
        }
    }

    suspend fun index(
        isCancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {},
        uptoEventSeq: Long = Long.MAX_VALUE, uptoHookSeq: Long = Long.MAX_VALUE,
    ): IndexResult = mutex.withLock {
        withContext(AnalysisDispatcher.dispatcher) { run(isCancelled, progress, uptoEventSeq, uptoHookSeq) }
    }

    private class Row(val ended: Boolean, val eventTotal: Long, val hookTotal: Long, val eventMark: Long, val hookMark: Long, val fmt: Long = 0)
    private fun stopResult(): IndexResult = if (stoppedByDelete) IndexResult.SessionDeleted else IndexResult.Cancelled

    /**
     * Al día. Si la sesión ya está CERRADA y completa ([finished]), se saca del registro del store: volver a pedirla
     * crea una instancia nueva que solo hace `ensureValFts` (sin reset ni inserts, sin carrera), así la unicidad por
     * instancia solo se conserva para sesiones VIVAS y el registro no crece sin cota (I1). Una viva nunca llega aquí con
     * [finished] (no está `ended`), así que queda fijada.
     */
    private fun done(): IndexResult {
        if (finished) store.releaseIndexer(sessionId, this)
        return IndexResult.UpToDate
    }
    private class Gone : RuntimeException()
    private class Stopped : RuntimeException()

    private fun row(db: SQLiteDatabase): Row? = db.rawQuery(
        "SELECT ended_at IS NOT NULL, event_count, hook_count, ana_event_seq, ana_hook_seq, ana_fmt FROM sessions WHERE id=?", arrayOf("$sessionId"),
    ).use { c -> if (c.moveToFirst()) Row(c.getInt(0) != 0, c.getLong(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5)) else null }

    private suspend fun run(isCancelled: () -> Boolean, progress: (Float) -> Unit, uptoE: Long, uptoH: Long): IndexResult {
        if (stopped) return stopResult()
        val db = store.writableDatabase
        try {
            if (!started) {
                val r = row(db) ?: return IndexResult.SessionDeleted
                // formato viejo (o sin versión): el índice de red usaba otro docid; se reconstruye entero, nunca se mezclan formatos
                val complete = r.ended && r.eventMark >= r.eventTotal && r.hookMark >= r.hookTotal && r.fmt == INDEX_FORMAT
                resetMemory()  // siempre: una instancia nueva o fallida no confía en su memoria
                if (complete) {
                    finished = true
                    inWrite(db) { AnalysisSchema.ensureValFts(db, sessionId) }
                } else {
                    reset(db)
                }
                started = true
            }
            while (true) {
                if (stopped) return stopResult()
                if (isCancelled()) return IndexResult.Cancelled
                val r = row(db) ?: return IndexResult.SessionDeleted
                _state.value = IndexState(r.eventMark, r.eventTotal, r.hookMark, r.hookTotal)
                progress(((r.eventMark + r.hookMark).toFloat() / (r.eventTotal + r.hookTotal).coerceAtLeast(1)).coerceIn(0f, 1f))
                val wantE = r.eventMark < minOf(uptoE, r.eventTotal)
                val wantH = r.hookMark < minOf(uptoH, r.hookTotal)
                val bounded = uptoE != Long.MAX_VALUE || uptoH != Long.MAX_VALUE
                val needsFinish = r.ended && !finished && !bounded
                if (!wantE && !wantH && !needsFinish) return done()
                val evs = if (wantE) store.events(sessionId, r.eventMark, chunk) else emptyList()
                val hks = ArrayList<HookRow>()
                var after = r.hookMark
                while (wantH && hks.size < chunk) {
                    val page = store.hooks(sessionId, after, minOf(chunk - hks.size, SessionStore.MAX_HOOK_PAGE))
                    if (page.isEmpty()) break
                    hks += page; after = page.last().seq
                }
                if (evs.isEmpty() && hks.isEmpty() && !needsFinish) return done()  // contadores por delante de las filas
                var eMark = r.eventMark
                for (e in evs) {
                    if (docBytes > MAX_BATCH_TEXT) break
                    ValueExtractor.fromEvent(e.seq, e.message).forEach(::addDoc); eMark = e.seq
                }
                var defs = store.hookDefs(sessionId)
                var reloaded = false
                var hMark = r.hookMark
                var maxTs = Long.MIN_VALUE
                for (h in hks) {
                    if (docBytes > MAX_BATCH_TEXT) break
                    if (h.hook.hookId !in defs && !reloaded) { defs = store.hookDefs(sessionId); reloaded = true }  // un reintento por lote
                    index(defs[h.hook.hookId], h)
                    lastHookSeq = h.seq; hMark = h.seq
                    if (h.hook.ts > maxTs) maxTs = h.hook.ts
                }
                if (maxTs != Long.MIN_VALUE) edges += pairer.drain(maxTs)
                // Último sublote de una sesión cerrada: se vacía todo en esta misma transacción.
                // (sin datos nuevos también cierra: contadores por delante de las filas no pueden dejarlo girando)
                val last = needsFinish && ((evs.isEmpty() && hks.isEmpty()) || (eMark >= r.eventTotal && hMark >= r.hookTotal))
                if (last) closeAll(maxOf(lastHookSeq, r.hookTotal))
                write(db, eMark, hMark, last)
                yield()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Gone) {
            clearBatch()
            return IndexResult.SessionDeleted
        } catch (e: Stopped) {
            clearBatch()
            return stopResult()
        } catch (e: Exception) {
            started = false  // lo calculado en memoria pudo quedar por delante de la base: la próxima vez se reconstruye
            clearBatch()
            Log.w("Inspector", "análisis: falló el indexado de la sesión $sessionId", e)
            return IndexResult.Failed(e)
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
            else -> ValueExtractor.fromHook(r.seq, r.hook, def?.name).forEach(::addDoc)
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
        val s = if (closeSeq >= 0) ++closeSeq else seq
        // El docid de red lleva el id de net_x (único por intercambio), no el seq: un gancho puede completar varios intercambios.
        val id = nextNetId++
        netRows += NetSummarizer.row(id, s, item)
        ValueExtractor.fromExchange(id, item).forEach(::addDoc)
    }

    /**
     * Vaciado final. Los intercambios que salen aquí no los completó ningún gancho concreto: cada uno recibe su PROPIO
     * `seq` de cierre (> el mayor `hooks.seq`, correlativo), así su docid y su `net_x.last_seq` no pueden chocar con
     * nada ya escrito (ni entre sí) sea cual sea el sublote o el momento del cierre. Esos `seq` no son de ningún gancho.
     */
    private fun closeAll(maxHookSeq: Long) {
        closeSeq = maxHookSeq
        try {
            for (m in reorder.flush()) assemble(m, maxHookSeq)
            for (id in conns.keys.toList()) closeConn(id, maxHookSeq)
        } finally {
            closeSeq = -1
        }
        edges += pairer.finish()
    }

    private fun addDoc(d: ValDoc) {
        docBytes += d.text.length
        docs.merge(d.docid, d.text) { a, b -> a + "\n" + b }
    }

    /** Escritura con la sesión revisada DENTRO de la transacción (si se borró, nada se recrea) y bajo el candado de [stop]. */
    private fun inWrite(db: SQLiteDatabase, body: () -> Unit) = ioLock.lockWith {
        if (stopped) throw Stopped()
        WriteHold.measured {
            db.beginTransaction()
            try {
                val alive = db.rawQuery("SELECT 1 FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() }
                if (!alive) throw Gone()
                body()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /**
     * Escritura de un sublote en transacciones CORTAS y SEPARADAS (I3): ninguna retiene el bloqueo > 15 ms. `net_x` y
     * `async_edges` (pocas filas) van primero en su propia transacción; el FTS va troceado por [writeDocsAndMarks], que
     * co-committea las marcas de agua SOLO en su última transacción (atómicas con el FTS: el docid es determinista, sin
     * esa atomicidad reanudar duplicaría). Un corte entre transacciones es seguro: toda instancia nueva de una sesión
     * incompleta hace `reset` (borra `net_x`/`async_edges` y la FTS) y reindexa desde las marcas.
     */
    private fun write(db: SQLiteDatabase, eventMark: Long, hookMark: Long, last: Boolean) {
        val fts = AnalysisSchema.valFts(sessionId)
        if (netRows.isNotEmpty()) inWrite(db) {
            db.compileStatement("INSERT INTO net_x VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use { st ->
                for (n in netRows) {
                    st.clearBindings(); st.bindLong(1, sessionId); st.bindLong(2, n.id); st.bindLong(3, n.connId)
                    st.bindString(4, n.method); st.bindString(5, n.url); st.bindString(6, n.host); st.bindString(7, n.path)
                    st.bindString(8, n.endpoint); st.bindLong(9, n.status.toLong()); st.bindLong(10, n.reqBytes)
                    st.bindLong(11, n.respBytes); st.bindLong(12, n.startTs); st.bindLong(13, n.endTs); st.bindLong(14, n.lastSeq)
                    st.executeInsert()
                }
            }
        }
        if (edges.isNotEmpty()) inWrite(db) {
            db.compileStatement("INSERT INTO async_edges VALUES(?,?,?,?,?,?,?,?)").use { st ->
                for (e in edges) {
                    st.clearBindings(); st.bindLong(1, sessionId); st.bindString(2, e.kind); st.bindLong(3, e.key)
                    st.bindLong(4, e.postTid.toLong()); st.bindLong(5, e.postTs); st.bindLong(6, e.runTid.toLong())
                    st.bindLong(7, e.runStart); if (e.runEnd == null) st.bindNull(8) else st.bindLong(8, e.runEnd)
                    st.executeInsert()
                }
            }
        }
        writeDocsAndMarks(db, fts, eventMark, hookMark)
        if (last) finished = true
        clearBatch()
    }

    /**
     * Inserta los documentos del FTS agrupándolos para que cada transacción no pase de [MAX_BATCH_TEXT] caracteres, así
     * ninguna retiene el bloqueo mucho tiempo (I3). Es lo que acota el vaciado de `closeAll` (hasta [MAX_CONNS]
     * conexiones): cada intercambio produce documentos con docid PROPIO, que se reparten en transacciones acotadas en
     * vez de ir todos en una. Las marcas de agua se co-commitean SOLO en la última transacción (atómicas con el FTS: el
     * docid es determinista; sin eso reanudar duplicaría). Un corte antes lo repara el `reset` de la próxima instancia
     * incompleta. No se parte un documento en filas con el mismo docid porque en FTS4 el docid ES el rowid (único).
     * shortcut: un ÚNICO documento > [MAX_BATCH_TEXT] (p. ej. un cuerpo HTTP de decenas de KB; `ValueExtractor` corta
     * cada valor a 64 KiB) va solo en su transacción pero entero, con una retención proporcional a su tamaño (~1.5 ms/
     * KiB). Son pocos por sesión; si el p99 real sube, partir el texto con un docid que lleve índice de trozo.
     */
    private fun writeDocsAndMarks(db: SQLiteDatabase, fts: String, eventMark: Long, hookMark: Long) {
        val marks = { db.execSQL("UPDATE sessions SET ana_event_seq=?, ana_hook_seq=? WHERE id=?", arrayOf<Any>(eventMark, hookMark, sessionId)) }
        val entries = docs.entries.toList()
        if (entries.isEmpty()) { inWrite(db) { marks() }; return }  // sublote sin documentos: las marcas avanzan igual
        var i = 0
        while (i < entries.size) {
            val group = ArrayList<Map.Entry<Long, String>>(); var bytes = 0
            // el primer doc entra siempre (uno solo grande queda aislado); los siguientes mientras no pasen del tope
            while (i < entries.size && (group.isEmpty() || bytes + entries[i].value.length <= MAX_BATCH_TEXT)) {
                group += entries[i]; bytes += entries[i].value.length; i++
            }
            val last = i >= entries.size
            inWrite(db) {
                db.compileStatement("INSERT INTO $fts(docid, v) VALUES(?,?)").use { st ->
                    for (e in group) { st.clearBindings(); st.bindLong(1, e.key); st.bindString(2, e.value); st.executeInsert() }
                }
                if (last) marks()
            }
        }
    }

    private fun clearBatch() { docs.clear(); docBytes = 0; netRows.clear(); edges.clear() }

    private fun resetMemory() {
        assembler = ConnectionAssembler(); reorder = newReorder(); conns.clear(); pairer = AsyncPairer()
        nextNetId = 1; lastHookSeq = 0; closeSeq = -1; finished = false
        clearBatch()
    }

    /**
     * Vuelve a cero lo de esta sesión (base y memoria) sin retener la escritura (I1). `net_x`/`async_edges` por lotes
     * ANTES de poner las marcas en 0: si se corta a mitad, una instancia nueva reinicia desde 0 igual (siempre `reset`
     * para una sesión incompleta) y no quedan filas duplicadas. La transacción del medio (renombrar la FTS a
     * `val_fts_gone_<id>`, marcas=0 y crear la FTS fresca) es atómica. El vaciado de la FTS vieja va en [sweepGone].
     */
    private fun reset(db: SQLiteDatabase) {
        store.deleteAnalysisRowsBatched(sessionId)
        inWrite(db) {
            AnalysisSchema.renameValFtsToGone(db, sessionId)
            db.execSQL("UPDATE sessions SET ana_event_seq=0, ana_hook_seq=0, ana_fmt=? WHERE id=?", arrayOf<Any>(INDEX_FORMAT, sessionId))
            AnalysisSchema.ensureValFts(db, sessionId)
        }
        AnalysisSchema.sweepGone(db)
        resetMemory()
    }

    companion object {
        const val MAX_CONNS = 256
        /** 2 = docid de red por id de net_x (1/0 = por seq de gancho). Súbelo si cambia el formato de docid. */
        const val INDEX_FORMAT = 2L
        // Tope de texto por transacción del FTS (I3): [writeDocsAndMarks] trocea para que NINGÚN INSERT pase de esto,
        // incluso un cuerpo HTTP grande o el vaciado de closeAll. Medido ~1.5 ms/KiB → 8 KiB ≈ ≤12 ms de trabajo de
        // inserción por transacción. shortcut: el TIEMPO total con el bloqueo puede superar 15 ms por el autocheckpoint
        // periódico del WAL (piso ~cientos de ms en el emulador, común a todo escritor, no al INSERT); eso NO lo acota
        // este valor — la puerta de la demo mira el p99 y la gestión de checkpoint quedó fuera de 3b.
        const val MAX_BATCH_TEXT = 8_000
    }
}
