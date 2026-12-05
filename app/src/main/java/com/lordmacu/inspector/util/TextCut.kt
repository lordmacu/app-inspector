package com.lordmacu.inspector.util

/**
 * Fin de un trozo de texto sin partir un carácter, mirando solo los bytes del trozo [from, end): llamarlo solo si quedan
 * bytes después. El cliente pide el siguiente desde `offset + len`, así que el carácter cortado va entero en el siguiente.
 * Si el trozo es un único carácter incompleto, no se recorta (len 0 dejaría al cliente en un bucle).
 */
object TextCut {
    /** UTF-8 (o el UTF-8 modificado de JNI): si el último carácter está incompleto, el trozo acaba antes de su primer byte. */
    fun utf8End(b: ByteArray, from: Int, end: Int): Int {
        var i = end - 1
        var cont = 0
        while (i >= from && cont < 3 && (b[i].toInt() and 0xC0) == 0x80) { i--; cont++ }
        if (i <= from) return end
        val lead = b[i].toInt() and 0xFF
        val need = when { lead >= 0xF0 -> 4; lead >= 0xE0 -> 3; lead >= 0xC0 -> 2; else -> 1 }
        return if (cont + 1 < need) i else end
    }

    /** UTF-16LE: largo par y sin dejar un surrogate alto (D800–DBFF) suelto al final; nunca deja el trozo vacío. */
    fun utf16leEnd(b: ByteArray, from: Int, end: Int): Int {
        var e = from + ((end - from) and 1.inv())
        if (e - from >= 4 && (b[e - 1].toInt() and 0xFC) == 0xD8) e -= 2
        return if (e > from) e else end  // 1 byte suelto: sin unidad entera; handleRead lo salta si es un offset impar
    }
}
