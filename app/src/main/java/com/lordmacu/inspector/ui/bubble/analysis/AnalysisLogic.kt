package com.lordmacu.inspector.ui.bubble.analysis

import com.lordmacu.inspector.analysis.Tap
import com.lordmacu.inspector.analysis.TapKind
import com.lordmacu.inspector.analysis.ThreadSlice
import com.lordmacu.inspector.analysis.ValueHit
import com.lordmacu.inspector.ui.NameResolver
import java.util.Locale

private val ES = Locale.forLanguageTag("es")

/** "850 µs", "12,3 ms", "1,4 s" (coma decimal). */
internal fun durationText(ns: Long): String = when {
    ns < 1_000_000 -> "${ns / 1_000} µs"
    Math.round(ns / 1e5) < 10_000 -> String.format(ES, "%.1f ms", ns / 1e6)  // 999,95 ms ya es "1,0 s"-ish: no mostrar 1000,0 ms
    else -> String.format(ES, "%.1f s", ns / 1e9)
}

/**
 * "14:02:11 · «Analizar» · AlTocar". [clock] da la hora de pared de un `ts` (el reloj es monótono; la burbuja lo
 * convierte); sin él se muestra solo el resto. Un cambio de pantalla se ve como "→ pantalla" (aproximado), nunca como toque.
 */
internal fun tapRow(t: Tap, names: NameResolver, clock: ((Long) -> String)? = null): String {
    val parts = ArrayList<String>()
    clock?.let { parts += it(t.ts) }
    if (t.kind == TapKind.SCREEN) {
        parts += "→ " + names.dotted(t.screen.orEmpty()).substringAfterLast('.')
        return parts.joinToString(" · ")
    }
    (t.text ?: t.viewId)?.let { parts += if (t.text != null) "«$it»" else it }
    t.listener?.let { parts += it.substringAfterLast('.') }
    return parts.joinToString(" · ")
}

/** "fx-handler · vía Handler (salto 1)"; el hilo principal (sin vía) solo el nombre. */
internal fun sliceLabel(s: ThreadSlice, threadName: String): String =
    if (s.via == null) threadName else "$threadName · vía ${s.via} (salto ${s.hop})"

/** "Indexando la sesión… 62 %" o null si está al día (o no hay nada grabado). [indexed]/[recorded] = eventos + ganchos. */
internal fun indexProgress(indexed: Long, recorded: Long): String? =
    if (recorded <= 0 || indexed >= recorded) null else "Indexando la sesión… ${(indexed * 100 / recorded).coerceIn(0, 99)} %"

/** Etiqueta de una aparición: la que armó `ValueOrigin` ("← retorno de Origen.token", "→ arg0 de Cadena.a", "respuesta de GET /token"). */
internal fun hitLabel(h: ValueHit): String = h.label.ifBlank {
    when {
        h.src == 2 -> "respuesta de red"
        h.role == 255 -> "← retorno"
        h.src == 3 -> "captura"
        else -> "→ arg${h.role}"
    }
}
