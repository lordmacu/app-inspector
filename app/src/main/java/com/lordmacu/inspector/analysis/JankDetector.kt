package com.lordmacu.inspector.analysis

/** Tirón del hilo principal. [source]: 0 = `async.msg.run` largo, 1 = marco raíz largo fuera de toda ejecución `msg`. */
data class Jank(
    val tid: Int, val startTs: Long, val endTs: Long, val responsibleKey: Long?, val source: Int,
    /** La ejecución `msg` no tiene cierre: su fin es una cota (hasta el siguiente run o el último ts), no un dato. */
    val unclosed: Boolean = false,
)

data class JankReport(val janks: List<Jank>, val warning: String?)

/**
 * Tirones del hilo principal = (a) ejecuciones `msg` más externas que pasan de `thresholdNs` (una sin cierre, `runEnd`
 * null, cuenta hasta el MENOR de: el último `ts` conocido del hilo ([mainLastTs] o el mayor visto en sus marcos/runs) y el
 * inicio del siguiente run del hilo; sale con `unclosed = true`)
 * y (b) marcos raíz (depth 0; el agente numera desde 0 por hilo) largos cuyo inicio NO cae dentro de ninguna
 * ejecución `msg` (mensajes nativos/de entrada sin gancho, o sin datos async).
 * Responsable = el marco MÁS PROFUNDO del hilo principal que empieza dentro del tirón (con [START_TOLERANCE_NS] de
 * margen: el `ts` del gancho y el del `Enter` no coinciden) y lo cubre al menos a la mitad (empate: el más largo).
 * Un ancestro que empieza antes no es candidato. [CallTreeBuilder] solo conserva marcos de >= `frameMinNs`, así que
 * con `thresholdNs < 2 * minFrameNs` se avisa ([analyze]), no se lanza.
 *
 * Complejidad: O(F log F + R log R) + O(J · (log F + k)), k = marcos que empiezan dentro de cada tirón. Máx. [MAX_JANKS].
 */
object JankDetector {
    const val MAX_JANKS = 5_000
    const val START_TOLERANCE_NS = 1_000_000L

    fun detect(
        mainTid: Int, frames: List<FrameSpan>, msgRuns: List<AsyncEdge>, thresholdNs: Long = 16_000_000,
        mainLastTs: Long? = null, minFrameNs: Long = CallTreeBuilder.DEFAULT_FRAME_MIN_NS,
    ): List<Jank> = analyze(mainTid, frames, msgRuns, thresholdNs, mainLastTs, minFrameNs).janks

    /** Como [detect] pero con aviso: si `minFrameNs > thresholdNs / 2` se rebaja a la mitad del umbral y se avisa (pueden faltar marcos). */
    fun analyze(
        mainTid: Int, frames: List<FrameSpan>, msgRuns: List<AsyncEdge>, thresholdNs: Long = 16_000_000,
        mainLastTs: Long? = null, minFrameNs: Long = CallTreeBuilder.DEFAULT_FRAME_MIN_NS,
    ): JankReport {
        val warning = if (minFrameNs > thresholdNs / 2)
            "Umbral de tirón ($thresholdNs ns) menor que 2 x el marco mínimo guardado ($minFrameNs ns): el responsable puede faltar" else null
        val main = frames.filter { it.tid == mainTid }.sortedBy { it.startTs }
        val runs = msgRuns.filter { it.kind == "msg" && it.runTid == mainTid }.sortedBy { it.runStart }
        val last = mainLastTs ?: maxOf(
            main.maxOfOrNull { it.endTs } ?: Long.MIN_VALUE, runs.maxOfOrNull { it.runEnd ?: it.runStart } ?: Long.MIN_VALUE,
        )
        // Ejecuciones más externas (las anidadas quedan dentro de su contenedora), disjuntas y ordenadas: [inicio, fin, sinCierre].
        val outer = ArrayList<LongArray>()
        for ((i, r) in runs.withIndex()) {
            val open = r.runEnd == null
            val nextStart = if (open) runs.subList(i + 1, runs.size).firstOrNull { it.runStart > r.runStart }?.runStart else null
            val end = maxOf(r.runEnd ?: minOf(last, nextStart ?: Long.MAX_VALUE), r.runStart)
            val prev = outer.lastOrNull()
            if (prev != null && r.runStart <= prev[1]) { if (end > prev[1]) prev[1] = end; if (open) prev[2] = 1 }
            else outer += longArrayOf(r.runStart, end, if (open) 1 else 0)
        }
        val spans = ArrayList<Triple<Long, Long, Int>>()
        val flags = HashMap<Long, Boolean>()
        for (o in outer) if (o[1] - o[0] > thresholdNs) { spans += Triple(o[0], o[1], 0); if (o[2] == 1L) flags[o[0]] = true }
        for (f in main) {
            if (f.depth != 0 || f.endTs - f.startTs <= thresholdNs || covered(outer, f.startTs)) continue
            spans += Triple(f.startTs, f.endTs, 1)
        }
        val janks = spans.sortedBy { it.first }.take(MAX_JANKS)
            .map { (s, e, src) -> Jank(mainTid, s, e, responsible(main, s, e), src, src == 0 && flags[s] == true) }
        return JankReport(janks, warning)
    }

    private fun covered(outer: List<LongArray>, ts: Long): Boolean {
        var lo = 0
        var hi = outer.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (outer[mid][0] <= ts + START_TOLERANCE_NS) lo = mid + 1 else hi = mid }
        return lo > 0 && ts <= outer[lo - 1][1]
    }

    private fun responsible(main: List<FrameSpan>, start: Long, end: Long): Long? {
        var lo = 0
        var hi = main.size
        val from = start - START_TOLERANCE_NS
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (main[mid].startTs < from) lo = mid + 1 else hi = mid }
        val half = (end - start) / 2
        var best: FrameSpan? = null
        var bestLen = -1L
        var i = lo
        while (i < main.size && main[i].startTs < end) {
            val f = main[i++]
            val len = minOf(f.endTs, end) - maxOf(f.startTs, start)
            if (len < half) continue
            val b = best
            if (b == null || f.depth > b.depth || (f.depth == b.depth && len > bestLen)) { best = f; bestLen = len }
        }
        return best?.key
    }
}
