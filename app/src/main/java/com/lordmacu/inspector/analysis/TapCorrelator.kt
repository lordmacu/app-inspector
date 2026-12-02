package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

enum class TapKind { CLICK, LONG_CLICK, SCREEN }

/**
 * [ts] = `ts` del `ui.click` (CLICK/LONG_CLICK) o `start_ts` del tramo (SCREEN). [screen]: en SCREEN la pantalla a la
 * que se llega; en CLICK la que abrió dentro de los 500 ms siguientes (medido), si hubo.
 */
data class Tap(
    val index: Int, val kind: TapKind, val ts: Long, val hookSeq: Long?, val text: String?, val viewId: String?,
    val cls: String?, val listener: String?, val screen: String?,
)

/** [via]: "Handler", "Executor", "Thread", "corrutina" (null en el hilo principal y en los hilos de `others`). */
data class ThreadSlice(val tid: Int, val from: Long, val to: Long, val via: String?, val hop: Int)

data class TapRun(
    val tap: Tap, val anchorTs: Long, val windowEnd: Long, val approximate: Boolean,
    val slices: List<ThreadSlice>, val others: List<ThreadSlice>,
)

/**
 * Qué es un toque: SOLO la entrada del gancho `ui.click`/`ui.longclick` del hilo principal (Views). Compose no produce
 * toques: sus cambios de pantalla (tramos NAV/FRAGMENT/ACTIVITY/DIALOG que abren sin un `ui.click` del hilo principal
 * en los 500 ms anteriores) se listan como `TapKind.SCREEN`, ancla APROXIMADA, nunca como toque. Nada se inventa.
 *
 * Complejidad: [taps] O((C + M + S) log) (listas ordenadas + búsqueda binaria, cada marca se usa una vez; la salida
 * ≤ C + S). [correlate]: O(E log E) para indexar los traspasos + O(hops · coincidencias · log E); tope de [MAX_SLICES]
 * tramos.
 */
object TapCorrelator {
    const val MARK_WINDOW_NS = 500_000_000L
    const val MAX_SLICES = 500
    private val SCREEN_KINDS = setOf(ScreenKind.NAV, ScreenKind.FRAGMENT, ScreenKind.ACTIVITY, ScreenKind.DIALOG)

    /** [cls]: traduce la firma del listener (`Lcom/x/Y;`); por defecto solo la pasa a puntos. */
    fun taps(
        clicks: List<HookRow>, clickDefs: Map<Int, AgentMessage.HookDef>, marks: List<UiMark>, screens: List<ScreenSpan>,
        mainTid: Int, cls: (String) -> String = ::plain,
    ): List<Tap> {
        val hooks = clicks.filter {
            it.hook.tid == mainTid && it.hook.phase == 0 && clickDefs[it.hook.hookId]?.name.let { n -> n == "ui.click" || n == "ui.longclick" }
        }.sortedBy { it.hook.ts }
        val ms = marks.filter { it.kind == 1 || it.kind == 2 }.sortedBy { it.ts }
        val used = BooleanArray(ms.size)
        val raw = ArrayList<Tap>(hooks.size)
        for (r in hooks) {
            val h = r.hook
            val mi = firstAtOrAfter(ms.size) { ms[it].ts >= h.ts }.let { s ->
                (s until ms.size).takeWhile { ms[it].ts - h.ts <= MARK_WINDOW_NS }.firstOrNull { !used[it] }
            }
            val mark = mi?.also { used[it] = true }?.let { ms[it] }
            val listener = (h.values.getOrNull(1) as? WireValue.Obj)?.let { cls(it.classSig) }
            val id = (h.values.getOrNull(2) as? WireValue.IntV)?.v?.takeIf { it != -1 && it != 0 }
            val long = clickDefs[h.hookId]?.name == "ui.longclick"
            raw += Tap(
                0, if (long) TapKind.LONG_CLICK else TapKind.CLICK, h.ts, r.seq,
                mark?.text?.takeIf { it.isNotEmpty() }, mark?.viewId?.takeIf { it.isNotEmpty() } ?: id?.let { "0x" + Integer.toHexString(it) },
                mark?.cls?.takeIf { it.isNotEmpty() }, listener, null,
            )
        }
        val clickTs = hooks.map { it.hook.ts }
        val screenTaps = ArrayList<Tap>()
        for (s in screens.sortedBy { it.startTs }) {
            if (s.kind !in SCREEN_KINDS) continue
            // ¿hay un ui.click del hilo principal en [start - 500 ms, start]? → ese toque lo absorbe.
            val i = firstAtOrAfter(clickTs.size) { clickTs[it] > s.startTs } - 1
            if (i >= 0 && s.startTs - clickTs[i] <= MARK_WINDOW_NS) {
                if (raw[i].screen == null) raw[i] = raw[i].copy(screen = s.name)
            } else {
                screenTaps += Tap(0, TapKind.SCREEN, s.startTs, null, null, null, null, null, s.name)
            }
        }
        return (raw + screenTaps).sortedBy { it.ts }.mapIndexed { i, t -> t.copy(index = i) }
    }

    fun correlate(
        tap: Tap, mainTid: Int, edges: List<AsyncEdge>, activeTids: Map<Int, LongRange>,
        windowNs: Long = 2_000_000_000, screenLookbackNs: Long = 300_000_000, maxHops: Int = 4,
    ): TapRun {
        val approximate = tap.kind == TapKind.SCREEN
        val anchor = if (approximate) tap.ts - screenLookbackNs else tap.ts
        val end = anchor + windowNs
        val slices = ArrayList<ThreadSlice>().apply { add(ThreadSlice(mainTid, anchor, end, null, 0)) }
        val byPost = edges.indices.groupBy { edges[it].postTid }.mapValues { (_, v) -> v.sortedBy { edges[it].postTs } }
        val used = HashSet<Int>()
        var frontier = listOf(slices[0])
        var hop = 0
        while (hop < maxHops && frontier.isNotEmpty() && slices.size < MAX_SLICES) {
            hop++
            val next = ArrayList<ThreadSlice>()
            for (s in frontier) {
                val list = byPost[s.tid] ?: continue
                val hi = minOf(s.to, end)
                var k = firstAtOrAfter(list.size) { edges[list[it]].postTs >= s.from }
                while (k < list.size && edges[list[k]].postTs <= hi && slices.size + next.size < MAX_SLICES) {
                    val ei = list[k++]
                    val e = edges[ei]
                    if (e.runStart > end || e.runStart < e.postTs || !used.add(ei)) continue
                    next += ThreadSlice(e.runTid, e.runStart, e.runEnd ?: end, via(e.kind), hop)
                }
            }
            slices += next.sortedBy { it.from }
            frontier = next
        }
        val covered = slices.mapTo(HashSet()) { it.tid }
        val others = activeTids.filter { (tid, r) -> tid !in covered && r.first <= end && r.last >= anchor }
            .map { (tid, r) -> ThreadSlice(tid, maxOf(r.first, anchor), minOf(r.last, end), null, 0) }.sortedBy { it.tid }
        return TapRun(tap, anchor, end, approximate, slices, others)
    }

    private fun via(kind: String) = when (kind) {
        "msg" -> "Handler"; "exec" -> "Executor"; "thread" -> "Thread"; "co" -> "corrutina"; else -> kind
    }

    /** Primer índice en `[0, n)` con [pred] verdadero (monótono), o n. */
    private inline fun firstAtOrAfter(n: Int, pred: (Int) -> Boolean): Int {
        var lo = 0
        var hi = n
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (pred(mid)) hi = mid else lo = mid + 1 }
        return lo
    }

    private fun plain(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')
}
