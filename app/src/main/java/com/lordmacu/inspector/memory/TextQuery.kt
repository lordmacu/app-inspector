package com.lordmacu.inspector.memory

object TextQuery {
    const val MAX_BYTES = 256

    /** Patrón en bytes: UTF-8, o hex (`636f72` o `63 6f 72`). */
    fun pattern(query: String, hex: Boolean): ByteArray {
        val b = if (hex) {
            val h = query.filterNot { it.isWhitespace() }
            if (h.length % 2 != 0 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                throw IllegalArgumentException("Hex inválido: $query")
            }
            ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } else query.toByteArray(Charsets.UTF_8)
        require(b.isNotEmpty()) { "Escribí qué buscar" }
        require(b.size <= MAX_BYTES) { "La búsqueda es demasiado larga (máximo $MAX_BYTES bytes)" }
        return b
    }
}
