package com.lordmacu.inspector.util

/** JSON mínimo a mano (salida para máquinas, §8d): solo hace falta escapar cadenas. */
object Json {
    fun quote(s: String?): String {
        if (s == null) return "null"
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' || c == ' ' || c == ' ' -> sb.append("\\u").append("%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }
}
