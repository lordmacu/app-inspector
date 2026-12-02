package com.lordmacu.inspector.analysis

/** Tirón del hilo principal. [source]: 0 = `async.msg.run` largo, 1 = marco raíz largo (sin datos async). */
data class Jank(val tid: Int, val startTs: Long, val endTs: Long, val responsibleKey: Long?, val source: Int)

/**
 * Tirones = ejecuciones de mensaje del hilo principal (`msg`) que pasan de `thresholdNs`; si no hay ninguna
 * ejecución `msg` registrada en el hilo principal (sin ganchos async), se usan los marcos raíz (depth 0) largos.
 * Responsable = el marco MÁS PROFUNDO del hilo principal que empieza dentro del tirón y lo cubre al menos a la mitad
 * (empate: el más largo). Un marco que empieza antes del tirón (ancestro) no es candidato.
 *
 * Complejidad: O(F log F) por ordenar los marcos + O(J · (log F + k)) con k = marcos que empiezan dentro de cada
 * tirón (búsqueda binaria por inicio). Se devuelven como mucho [MAX_JANKS] tirones, los primeros por tiempo.
 */
object JankDetector {
    const val MAX_JANKS = 5_000

    fun detect(
        mainTid: Int, frames: List<FrameSpan>, msgRuns: List<AsyncEdge>, thresholdNs: Long = 16_000_000,
    ): List<Jank> {
        val main = frames.filter { it.tid == mainTid }.sortedBy { it.startTs }
        val runs = msgRuns.filter { it.kind == "msg" && it.runTid == mainTid }
        val spans: List<Triple<Long, Long, Int>> = if (runs.isNotEmpty()) {
            runs.mapNotNull { r -> r.runEnd?.takeIf { it - r.runStart > thresholdNs }?.let { Triple(r.runStart, it, 0) } }
        } else {
            main.filter { it.depth == 0 && it.endTs - it.startTs > thresholdNs }.map { Triple(it.startTs, it.endTs, 1) }
        }
        return spans.sortedBy { it.first }.take(MAX_JANKS).map { (s, e, src) -> Jank(mainTid, s, e, responsible(main, s, e), src) }
    }

    private fun responsible(main: List<FrameSpan>, start: Long, end: Long): Long? {
        var lo = 0
        var hi = main.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (main[mid].startTs < start) lo = mid + 1 else hi = mid }
        val half = (end - start) / 2
        var best: FrameSpan? = null
        var bestLen = -1L
        var i = lo
        while (i < main.size && main[i].startTs < end) {
            val f = main[i++]
            val len = minOf(f.endTs, end) - f.startTs
            if (len < half) continue
            val b = best
            if (b == null || f.depth > b.depth || (f.depth == b.depth && len > bestLen)) { best = f; bestLen = len }
        }
        return best?.key
    }
}
