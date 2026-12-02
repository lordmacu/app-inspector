package com.lordmacu.inspector.api

/** Topes compartidos por los comandos de la API para que una respuesta nunca crezca sin límite. */
object Compact {
    const val MAX_TEXT = 512
    const val MAX_BODY = 8 * 1024

    /** Texto recortado a [MAX_TEXT] caracteres (sin partir un par suplente) y si hubo recorte. */
    fun text(s: String): Pair<String, Boolean> {
        if (s.length <= MAX_TEXT) return s to false
        var end = MAX_TEXT
        if (Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end) to true
    }

    /** Tamaño de página: [def] si falta, siempre entre 1 y [max]. */
    fun page(limit: Int?, def: Int, max: Int): Int = (limit ?: def).coerceIn(1, max)
}
