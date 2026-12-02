package com.lordmacu.inspector.intervene

/** Espejo línea a línea de `parseCond` (agent/src/ivcond.cpp); solo valida. Vacío = sin condición (válido). */
object ConditionText {
    fun isValid(text: String): Boolean {
        val t = trim(text)
        if (t.isEmpty()) return true
        val op = t.indexOfFirst { it == '=' || it == '!' }
        if (op < 0 || op + 1 >= t.length || t[op + 1] != '=') return false
        val origin = trim(t.substring(0, op))
        val lit = trim(t.substring(op + 2))
        if (origin.isEmpty() || lit.isEmpty()) return false
        return validOrigin(origin) && validLiteral(lit)
    }

    private fun trim(s: String) = s.trim(' ', '\t')
    private fun isDigit(c: Char) = c in '0'..'9'
    private fun isIdent(s: String) =
        s.isNotEmpty() && !isDigit(s[0]) && s.all { it == '_' || it == '$' || isDigit(it) || it in 'a'..'z' || it in 'A'..'Z' }

    private fun validType(t: String): Boolean {
        var i = 0
        while (i < t.length && t[i] == '[') i++
        if (i > 255 || i >= t.length) return false
        if (t[i] == 'L') {
            val semi = t.indexOf(';', i)
            if (semi != t.length - 1 || semi == i + 1) return false
            return (i + 1 until semi).none { t[it] == '.' || t[it] == '[' || t[it] == ';' }
        }
        return i + 1 == t.length && t[i] in "ZBCSIJFD"
    }

    private fun validOrigin(o: String): Boolean {
        val seg = o.split('.')
        val head = seg[0]
        val isThis = head == "this"
        if (!isThis) {
            if (head.length < 4 || !head.startsWith("arg")) return false
            val n = head.substring(3)
            if (n.length > 3 || !n.all(::isDigit) || n.toInt() > 254) return false
        }
        val hops = seg.size - 1
        if (hops > 3 || (isThis && hops == 0)) return false
        for (k in 1 until seg.size) {
            val colon = seg[k].indexOf(':')
            if (colon < 0) return false
            val name = seg[k].substring(0, colon)
            val type = seg[k].substring(colon + 1)
            if (!isIdent(name) || !validType(type)) return false
            if (k + 1 < seg.size && type[0] != 'L') return false
        }
        return true
    }

    private fun validLiteral(l: String): Boolean {
        if (l == "null" || l == "true" || l == "false") return true
        if (l.length >= 2 && l[0] == '"') {
            if (l.last() != '"') return false
            var k = 1
            while (k + 1 < l.length) {
                val c = l[k]
                if (c == '"') return false
                if (c == '\\') {
                    if (k + 2 >= l.length) return false
                    if (l[++k] !in "\"\\nt") return false
                }
                k++
            }
            return true
        }
        val k = if (l[0] == '-') 1 else 0
        if (k >= l.length || l.length - k > 19 || !l.substring(k).all(::isDigit)) return false
        return l.toLongOrNull() != null // fuera del rango de int64 se rechaza
    }
}
