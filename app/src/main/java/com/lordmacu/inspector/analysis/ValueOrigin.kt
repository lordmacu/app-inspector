package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.wire.AgentMessage

/** src: 0 traza, 1 gancho, 2 red, 3 captura. Para src 3, `seq` = `captures.id` y `role` = 255 si la ruta es `ret.*`, 256 si `this.*`, N si `argN.*`. */
data class ValueHit(val ts: Long, val src: Int, val seq: Long, val role: Int, val tid: Int, val label: String, val value: String)

data class OriginResult(
    val query: String, val first: ValueHit?, val origin: ValueHit?, val outsideTrace: Boolean,
    val path: List<ValueHit>, val total: Int, val truncated: Boolean,
)

/**
 * Núcleo puro de "¿de dónde salió este valor?": consulta FTS, construcción de apariciones y análisis. La parte con
 * `SessionStore`/FTS/capturas (`find`, `findObject`) la cablea la Task 4 sobre estas funciones.
 *
 * Origen = la PRIMERA aparición (por `ts`, luego src y seq) que sea retorno (rol 255), valor de gancho (src 1) o
 * respuesta de red (src 2, rol 301). Si la primera de todas no es de esas (es un argumento o un pedido),
 * `outsideTrace = true` ("origen fuera de la traza"); `origin` sigue siendo la primera candidata posterior, si la hay.
 * Recorrido = todas las apariciones después de la primera, plegando seguidas iguales (mismo src, rol y etiqueta → "×N").
 *
 * Complejidad de [analyze]: O(n log n) por el orden (n = apariciones candidatas, ya acotadas por el FTS), O(n · |texto|)
 * por verificar "contiene"; el recorrido se corta en `limit` filas (`truncated`).
 */
object ValueOrigin {
    private const val MAX_TOKENS = 32

    /** Frase FTS: tokens alfanuméricos entre comillas, el último con `*` (prefijo). Texto sin tokens → "". */
    fun ftsQuery(text: String): String {
        val toks = text.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.take(MAX_TOKENS)
        if (toks.isEmpty()) return ""
        val q = toks.joinToString(" ") { it.replace("\"", "\"\"") }
        return "\"$q*\""
    }

    fun isOriginCandidate(h: ValueHit): Boolean = h.role == ValueExtractor.ROLE_RET || h.src == 1 || (h.src == 2 && h.role == ValueExtractor.ROLE_RESP)

    fun analyze(query: String, hits: List<ValueHit>, caseSensitive: Boolean = true, limit: Int = 200): OriginResult {
        val found = hits.filter { it.value.contains(query, ignoreCase = !caseSensitive) }
            .sortedWith(compareBy({ it.ts }, { it.src }, { it.seq }, { it.role }))
        val first = found.firstOrNull()
        val origin = found.firstOrNull(::isOriginCandidate)
        val folded = fold(found.drop(1))
        return OriginResult(
            query, first, origin, outsideTrace = first != null && !isOriginCandidate(first),
            path = folded.take(limit), total = found.size, truncated = folded.size > limit,
        )
    }

    private fun fold(hits: List<ValueHit>): List<ValueHit> {
        val out = ArrayList<ValueHit>()
        var run = 0
        for (h in hits) {
            val last = out.lastOrNull()
            if (last != null && last.src == h.src && last.role == h.role && last.label.substringBeforeLast(" ×") == h.label) {
                run++
                out[out.size - 1] = last.copy(label = "${h.label} ×$run")
            } else { run = 1; out += h }
        }
        return out
    }

    // ---- apariciones (etiquetas en español) ----

    fun hitsFromEvent(seq: Long, m: AgentMessage, methodName: (Long) -> String): List<ValueHit> = when (m) {
        is AgentMessage.Enter -> ValueExtractor.fromEvent(seq, m).map { d ->
            val role = ValueExtractor.decode(d.docid).third
            ValueHit(m.ts, 0, seq, role, m.tid, "→ arg$role de ${methodName(m.key)}", d.text)
        }
        is AgentMessage.Exit -> ValueExtractor.fromEvent(seq, m).map { d ->
            ValueHit(m.ts, 0, seq, ValueExtractor.ROLE_RET, m.tid, "← retorno de ${methodName(m.key)}", d.text)
        }
        else -> emptyList()
    }

    fun hitsFromHook(seq: Long, h: AgentMessage.Hook, def: AgentMessage.HookDef?): List<ValueHit> =
        ValueExtractor.fromHook(seq, h).map { d ->
            ValueHit(h.ts, 1, seq, ValueExtractor.decode(d.docid).third, h.tid, "gancho ${def?.name ?: "#" + h.hookId}", d.text)
        }

    fun hitsFromExchange(seq: Long, x: HttpExchange): List<ValueHit> {
        val path = NetSummarizer.row(0, seq, x).path
        return ValueExtractor.fromExchange(seq, x).map { d ->
            val resp = ValueExtractor.decode(d.docid).third == ValueExtractor.ROLE_RESP
            ValueHit(
                if (resp) x.endTs else x.startTs, 2, seq, if (resp) ValueExtractor.ROLE_RESP else ValueExtractor.ROLE_REQ,
                0, (if (resp) "respuesta de " else "pedido de ") + "${x.method} $path", d.text,
            )
        }
    }
}
