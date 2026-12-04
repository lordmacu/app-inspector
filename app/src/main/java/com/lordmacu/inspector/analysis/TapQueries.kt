package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage

data class MethodLine(val name: String, val calls: Long, val totalNs: Long)

/** [via] null en el hilo principal. [methods]: top [TapQueries.TOP_METHODS] por tiempo total dentro de la porción. */
data class ThreadDetail(val tid: Int, val name: String, val via: String?, val hop: Int, val from: Long, val to: Long, val methods: List<MethodLine>)

data class OtherThread(val tid: Int, val name: String, val events: Int)

/** [truncated]: la ventana tenía más de [TapQueries.MAX_WINDOW_EVENTS] eventos; el resto no se leyó. */
data class TapDetail(val tap: Tap, val run: TapRun, val threads: List<ThreadDetail>, val others: List<OtherThread>, val truncated: Boolean)

/**
 * Toques de una sesión y qué corrió tras cada uno, sobre las tablas existentes (`hooks`, `ui_marks`, `screens`,
 * `events`, `async_edges`). La ventana de eventos se localiza con [SeqTime] (búsqueda binaria; sin índices nuevos).
 *
 * Complejidad: `taps` O(H_ui + M + S) con H_ui los ganchos de categoría `ui` (paginados). `run` O(E_ventana) con
 * E_ventana los eventos de la ventana (tope [MAX_WINDOW_EVENTS]) + las filas de `async_edges` de la ventana (tope [MAX_EDGES]).
 */
object TapQueries {
    const val TOP_METHODS = 50
    const val MAX_WINDOW_EVENTS = 300_000
    const val MAX_EDGES = 100_000
    private const val PAGE = 1000

    /** Hilo principal de la sesión: el llamado "main" o, si no, el de tid = pid (en Android coinciden). */
    internal fun mainTid(store: SessionStore, sessionId: Long): Int {
        val threads = store.threads(sessionId)
        threads.entries.firstOrNull { it.value == "main" }?.let { return it.key }
        return store.sessions().firstOrNull { it.id == sessionId }?.pid ?: 0
    }

    private fun allMarks(store: SessionStore, id: Long): List<UiMark> {
        val out = ArrayList<UiMark>()
        var after = 0L
        while (true) {
            val page = store.marks(id, after, PAGE)
            if (page.isEmpty()) break
            page.forEach { out += it.second }
            after = page.last().first
        }
        return out
    }

    private fun uiHooks(store: SessionStore, id: Long): List<HookRow> {
        val out = ArrayList<HookRow>()
        var after = 0L
        while (true) {
            val page = store.hooks(id, after, PAGE, "ui")
            if (page.isEmpty()) break
            out += page
            after = page.last().seq
        }
        return out
    }

    suspend fun taps(store: SessionStore, sessionId: Long): List<Tap> = taps(store, sessionId, mainTid(store, sessionId))

    private fun taps(store: SessionStore, sessionId: Long, main: Int): List<Tap> =
        TapCorrelator.taps(uiHooks(store, sessionId), store.hookDefs(sessionId), allMarks(store, sessionId), store.screens(sessionId, Int.MAX_VALUE), main)

    suspend fun run(store: SessionStore, sessionId: Long, index: Int, names: NameResolver): TapDetail {
        val main = mainTid(store, sessionId)
        val tap = taps(store, sessionId, main).getOrNull(index) ?: throw NoSuchElementException("no existe el toque $index")
        store.analysisIndexer(sessionId).ensureIndexed()
        val approximate = tap.kind == TapKind.SCREEN
        val anchor = if (approximate) tap.ts - 300_000_000L else tap.ts
        val end = anchor + 2_000_000_000L
        // Aristas: publicadas hasta el fin de la ventana y cuya ejecución no terminó antes del ancla.
        val edges = ArrayList<AsyncEdge>()
        store.readableDatabase.rawQuery(
            "SELECT kind, key, post_tid, post_ts, run_tid, run_start, run_end FROM async_edges WHERE session_id=? AND post_ts<=? AND (run_end IS NULL OR run_end>=?) LIMIT $MAX_EDGES",
            arrayOf("$sessionId", "$end", "$anchor"),
        ).use { c ->
            while (c.moveToNext()) edges += AsyncEdge(c.getString(0), c.getLong(1), c.getInt(2), c.getLong(3), c.getInt(4), c.getLong(5), if (c.isNull(6)) null else c.getLong(6))
        }
        // Eventos de la ventana (el `ts` no es monótono con `seq`: se acota con holgura y se filtra por `ts`).
        val lo = maxOf(0L, SeqTime.eventSeqAtOrBefore(store, sessionId, anchor) - 1)
        val hi = SeqTime.eventSeqAtOrAfter(store, sessionId, end)
        val inWindow = ArrayList<AgentMessage>()
        var truncated = false
        var after = lo
        scan@ while (after < hi) {
            val page = store.events(sessionId, after, PAGE)
            if (page.isEmpty()) break
            for (r in page) {
                after = r.seq
                if (r.seq > hi) break@scan
                val ts = when (val m = r.message) { is AgentMessage.Enter -> m.ts; is AgentMessage.Exit -> m.ts; else -> continue }
                if (ts < anchor || ts > end) continue
                if (inWindow.size >= MAX_WINDOW_EVENTS) { truncated = true; break@scan }
                inWindow += r.message
            }
        }
        fun tidOf(m: AgentMessage) = when (m) { is AgentMessage.Enter -> m.tid; is AgentMessage.Exit -> m.tid; else -> -1 }
        fun tsOf(m: AgentMessage) = when (m) { is AgentMessage.Enter -> m.ts; is AgentMessage.Exit -> (m as AgentMessage.Exit).ts; else -> 0L }
        val active = HashMap<Int, LongRange>()
        val counts = HashMap<Int, Int>()
        for (m in inWindow) {
            val t = tidOf(m); val ts = tsOf(m)
            val r = active[t]
            active[t] = if (r == null) ts..ts else minOf(r.first, ts)..maxOf(r.last, ts)
            counts.merge(t, 1, Int::plus)
        }
        val run = TapCorrelator.correlate(tap, main, edges, active)
        val threadNames = store.threads(sessionId)
        val methods = store.methods(sessionId)
        fun tname(t: Int) = threadNames[t] ?: "tid $t"
        val byTid = inWindow.groupBy(::tidOf)  // una vez: antes cada tajada recorría toda la ventana (hasta 500 x 300k)
        val details = run.slices.map { s ->
            val b = CallTreeBuilder()
            for (m in byTid[s.tid].orEmpty()) if (tsOf(m) in s.from..s.to) b.feed(m)
            val prof = b.finish(s.to)
            val lines = prof.methods.values.sortedByDescending { it.totalNs }.take(TOP_METHODS).map {
                MethodLine(methods[it.key]?.let { d -> names.method(d) } ?: ("0x" + java.lang.Long.toHexString(it.key)), it.calls, it.totalNs)
            }
            ThreadDetail(s.tid, tname(s.tid), s.via, s.hop, s.from, s.to, lines)
        }
        val others = run.others.map { OtherThread(it.tid, tname(it.tid), counts[it.tid] ?: 0) }
        return TapDetail(tap, run, details, others, truncated)
    }
}
