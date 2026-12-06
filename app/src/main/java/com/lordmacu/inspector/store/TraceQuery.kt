package com.lordmacu.inspector.store

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

/** Filtro de la traza sobre toda la sesión: texto (clase/método, real u ofuscado), hilos y tramo de `seq`. */
data class TraceQuery(val text: String? = null, val tids: Set<Int> = emptySet(), val seqRange: LongRange? = null) {
    val isEmpty get() = text.isNullOrBlank() && tids.isEmpty() && seqRange == null
}

/** Una pasada de [TraceSearch.page]: filas, hasta qué `seq` se revisó y si ya no queda nada por revisar. */
class TracePage(val rows: List<EventRow>, val scannedUpTo: Long, val done: Boolean)

/** La búsqueda de métodos superó su presupuesto de tiempo (regex costoso o sesión enorme). */
open class SearchTimeout(msg: String = "la búsqueda de métodos superó el tiempo máximo: acota el texto o la regex") : RuntimeException(msg)

/** Ya hay [TraceSearch.MAX_REGEX_WORKERS] búsquedas regex en curso (un hilo abandonado sigue ocupando su plaza hasta que sale de verdad). */
class SearchBusy : SearchTimeout("hay demasiadas búsquedas regex en curso en el dispositivo: reintenta en unos segundos o usa texto sin regex")

private class Timed(private val s: String, private val deadlineMs: Long, private val cancelled: java.util.concurrent.atomic.AtomicBoolean) : CharSequence {
    private var n = 0
    override val length get() = s.length
    // Solo ayuda en JVM: Android convierte el CharSequence a String antes de pasarlo a ICU y esto no se llama (ahí corta el hilo trabajador)
    override fun get(index: Int): Char { if ((++n and 255) == 0 && (cancelled.get() || System.currentTimeMillis() > deadlineMs)) throw SearchTimeout(); return s[index] }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = Timed(s.substring(startIndex, endIndex), deadlineMs, cancelled)
    override fun toString() = s
}

object TraceSearch {
    private const val BLOCK = 2_000
    const val MAX_REGEX_WORKERS = 2
    // En Android ICU no pasa por Timed: un match costoso no se puede cortar. Se acota cuántos pueden estar vivos a la vez, y la plaza
    // se libera solo cuando el hilo SALE, no cuando vence el deadline de quien lo pidió.
    private val regexSlots = java.util.concurrent.Semaphore(MAX_REGEX_WORKERS)
    internal val liveRegexWorkers = java.util.concurrent.atomic.AtomicInteger()

    /** Claves de `methods` cuyo nombre contiene el texto; null = sin filtro de texto. Cancelable. */
    suspend fun keysMatching(store: SessionStore, sessionId: Long, q: TraceQuery, d: Deobfuscator?, re: Regex? = null, deadlineMs: Long = Long.MAX_VALUE, literal: String? = null): Set<Long>? {
        if (literal != null) {
            // subcadena sin distinguir mayúsculas contra `clase.método` ofuscado y real; sin hilo ni plaza de regex
            val names = NameResolver.of(d)
            val keys = HashSet<Long>()
            var i = 0
            for (m in store.methods(sessionId).values) {
                if (++i % 500 == 0) yield()
                if (System.currentTimeMillis() > deadlineMs) throw SearchTimeout()
                val obf = m.classSig.removePrefix("L").removeSuffix(";").replace('/', '.') + "." + m.name
                if (obf.contains(literal, ignoreCase = true) || names.method(m).contains(literal, ignoreCase = true)) keys.add(m.key)
            }
            return keys
        }
        if (re != null) {
            // `clase.método` ofuscado y real; sin anclar (el usuario pone ^/$). El regex de Java no se interrumpe a mitad, así que se evalúa
            // en un hilo daemon y, al vencer el presupuesto, se abandona (la bandera lo corta entre métodos y, en JVM, dentro del match).
            val names = NameResolver.of(d)
            val methods = store.methods(sessionId).values.toList()
            if (!regexSlots.tryAcquire()) throw SearchBusy()
            liveRegexWorkers.incrementAndGet()
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val keys = HashSet<Long>()
            var failure: Throwable? = null
            val worker = Thread({
                try {
                    for (m in methods) {
                        if (cancelled.get() || System.currentTimeMillis() > deadlineMs) throw SearchTimeout()
                        val obf = m.classSig.removePrefix("L").removeSuffix(";").replace('/', '.') + "." + m.name
                        if (re.containsMatchIn(Timed(obf, deadlineMs, cancelled)) || re.containsMatchIn(Timed(names.method(m), deadlineMs, cancelled))) synchronized(keys) { keys.add(m.key) }
                    }
                } catch (e: Throwable) { failure = e } finally { liveRegexWorkers.decrementAndGet(); regexSlots.release() }
            }, "trace-match").also {
                it.isDaemon = true
                try { it.start() } catch (e: Throwable) { liveRegexWorkers.decrementAndGet(); regexSlots.release(); throw e }
            }
            try {
                while (worker.isAlive) {
                    if (System.currentTimeMillis() > deadlineMs) { cancelled.set(true); throw SearchTimeout() }
                    worker.join(10)
                    yield()
                }
            } catch (e: CancellationException) { cancelled.set(true); throw e }
            failure?.let { throw it }
            return synchronized(keys) { keys.toSet() }
        }
        val t = q.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val keys = HashSet<Long>()
        // instr y no LIKE: `_` y `%` del texto no son comodines. `com.a.Net` también encuentra `Lcom/a/Net;`.
        store.readableDatabase.rawQuery(
            "SELECT key FROM methods WHERE session_id=? AND (instr(lower(class_sig), lower(?)) > 0 OR instr(lower(class_sig), lower(?)) > 0 OR instr(lower(name), lower(?)) > 0)",
            arrayOf("$sessionId", t, t.replace('.', '/'), t),
        ).use { while (it.moveToNext()) keys.add(it.getLong(0)) }
        if (d != null) {
            // Al revés que enumerar el mapping: se pregunta por cada método que la sesión sí tiene.
            var i = 0
            for (m in store.methods(sessionId).values) {
                if (++i % 500 == 0) yield()
                if (m.key !in keys && d.matchesReal(m.classSig, m.name, t)) keys.add(m.key)
            }
        }
        return keys
    }

    /**
     * Eventos con `seq > afterSeq` que cumplen [q]: hilo y rango en SQL, `key` en Kotlin (sin `IN` de miles de claves) y
     * el `payload` solo de los que coinciden. Devuelve al llenar [limit], al agotar la sesión o al pasar [budgetMs]
     * (siempre revisa un bloque); `scannedUpTo` es desde donde se reanuda. Cede entre bloques para cancelarse.
     */
    suspend fun page(
        store: SessionStore, sessionId: Long, q: TraceQuery, keys: Set<Long>?, afterSeq: Long, limit: Int, budgetMs: Long = 300,
    ): TracePage {
        val t0 = System.nanoTime()
        val out = ArrayList<EventRow>()
        var cursor = maxOf(afterSeq, (q.seqRange?.first ?: 1L) - 1)
        val last = q.seqRange?.last ?: Long.MAX_VALUE
        val db = store.readableDatabase
        val sql = "SELECT seq, kind, ts, tid, depth, key, threw FROM events WHERE session_id=? AND seq>? AND seq<=?" +
            (if (q.tids.isEmpty()) "" else " AND tid IN (${q.tids.joinToString(",")})") + " ORDER BY seq LIMIT $BLOCK"
        var done = false
        while (true) {
            if (cursor >= last) { done = true; break }
            var n = 0
            var full = false
            db.rawQuery(sql, arrayOf("$sessionId", "$cursor", "$last")).use { c ->
                while (c.moveToNext()) {
                    n++; cursor = c.getLong(0)
                    val key = c.getLong(5)
                    if (keys != null && key !in keys) continue
                    val kind = c.getInt(1)
                    if (kind != SessionStore.KIND_ENTER && kind != SessionStore.KIND_EXIT) continue
                    val payload = db.rawQuery("SELECT payload FROM events WHERE session_id=? AND seq=?", arrayOf("$sessionId", "$cursor"))
                        .use { p -> if (p.moveToFirst()) p.getBlob(0) else null } ?: continue
                    val ts = c.getLong(2); val tid = c.getInt(3); val depth = c.getInt(4)
                    out.add(
                        EventRow(
                            cursor,
                            if (kind == SessionStore.KIND_ENTER) AgentMessage.Enter(ts, tid, depth, key, ValueCodec.decodeList(payload))
                            else AgentMessage.Exit(ts, tid, depth, key, c.getInt(6) != 0, ValueCodec.decode(payload)),
                        ),
                    )
                    if (out.size >= limit) { full = true; break }
                }
            }
            if (full) break
            if (n < BLOCK) { done = true; break }
            yield()  // punto de cancelación entre bloques
            if ((System.nanoTime() - t0) / 1_000_000 >= budgetMs) break
        }
        return TracePage(out, cursor, done)
    }
}

/** Estado de una búsqueda en curso; lo que ve la interfaz. */
data class SearchState(
    val rows: List<EventRow> = emptyList(), val scannedUpTo: Long = 0, val done: Boolean = false, val capped: Boolean = false,
    val error: String? = null, val defs: Map<Long, AgentMessage.MethodDef> = emptyMap(), val threads: Map<Int, String> = emptyMap(),
)

/** Una consulta: calcula las claves una sola vez y avanza por presupuesto de tiempo. Solo lanza si la cancelan. */
class TraceSearchRun(private val store: SessionStore, private val sessionId: Long, private val q: TraceQuery, private val d: Deobfuscator?) {
    private var keys: Set<Long>? = null
    private var keysReady = false

    /** Un paso desde [prev] (hasta [pageSize] filas nuevas). Errores de SQLite o base cerrada vuelven en `error`. */
    suspend fun step(prev: SearchState, pageSize: Int = 500, budgetMs: Long = 300): SearchState = try {
        if (!keysReady) { keys = TraceSearch.keysMatching(store, sessionId, q, d); keysReady = true }
        val page = TraceSearch.page(store, sessionId, q, keys, prev.scannedUpTo, pageSize, budgetMs)
        var defs = prev.defs
        var threads = prev.threads
        if (page.rows.any { it.message.keyOf() !in defs }) defs = store.methods(sessionId)
        if (page.rows.any { it.message.tidOf() !in threads }) threads = store.threads(sessionId)
        val all = prev.rows + page.rows
        val capped = all.size >= MAX_RESULTS
        prev.copy(rows = all.take(MAX_RESULTS), scannedUpTo = page.scannedUpTo, done = page.done || capped, capped = capped, error = null, defs = defs, threads = threads)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        prev.copy(error = "No se pudo buscar en la sesión (${e.javaClass.simpleName})", done = true)
    }

    companion object { const val MAX_RESULTS = 5_000 }
}

private fun AgentMessage.keyOf(): Long = when (this) { is AgentMessage.Enter -> key; is AgentMessage.Exit -> key; else -> 0L }
private fun AgentMessage.tidOf(): Int = when (this) { is AgentMessage.Enter -> tid; is AgentMessage.Exit -> tid; else -> 0 }
