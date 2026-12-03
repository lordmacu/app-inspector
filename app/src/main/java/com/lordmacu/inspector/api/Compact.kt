package com.lordmacu.inspector.api

/** Topes compartidos por los comandos de la API para que una respuesta nunca crezca sin límite. */
object Compact {
    const val MAX_TEXT = 512
    const val MAX_HEADER = 4096  // cabeceras enteras (p. ej. tokens/SPKI); el mismo tope que el volcado de NetDump
    const val MAX_BODY = 8 * 1024

    /** Texto recortado a [max] caracteres (sin partir un par suplente) y si hubo recorte. */
    fun text(s: String, max: Int = MAX_TEXT): Pair<String, Boolean> {
        if (s.length <= max) return s to false
        var end = max
        if (Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end) to true
    }

    /** Tamaño de página: [def] si falta, siempre entre 1 y [max]. */
    fun page(limit: Int?, def: Int, max: Int): Int = (limit ?: def).coerceIn(1, max)
}
