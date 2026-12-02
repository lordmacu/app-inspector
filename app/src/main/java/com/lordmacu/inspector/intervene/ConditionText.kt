package com.lordmacu.inspector.intervene

/**
 * Validador espejo de `ivcond` del agente: `<origen> (==|!=) <literal>`; origen `argN`, `this.<campo>:<tipo>[.…]` o
 * `argN.<campo>:<tipo>[.…]` (hasta 3 saltos); literal entero, `true`/`false`, `null` o `"texto"`. Vacío = sin condición.
 */
object ConditionText {
    private const val MAX_HOPS = 3

    fun isValid(text: String): Boolean = Parser(text).run()

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i] == ' ') i++ }
        fun peek(): Char = if (i < s.length) s[i] else '\u0000'

        fun run(): Boolean {
            ws()
            if (i >= s.length) return true
            if (!origin()) return false
            ws()
            if (!(s.startsWith("==", i) || s.startsWith("!=", i))) return false
            i += 2
            ws()
            if (!literal()) return false
            ws()
            return i == s.length
        }

        fun origin(): Boolean {
            val needHop: Boolean
            if (s.startsWith("this", i)) {
                i += 4
                needHop = true
            } else if (s.startsWith("arg", i)) {
                i += 3
                val st = i
                while (peek() in '0'..'9') i++
                if (i == st || i - st > 3 || s.substring(st, i).toInt() > 255) return false
                needHop = false
            } else return false
            var hops = 0
            while (peek() == '.') {
                i++
                if (++hops > MAX_HOPS) return false
                val st = i
                while (peek().isLetterOrDigit() || peek() == '_' || peek() == '$') i++
                if (i == st || s[st].isDigit() || peek() != ':') return false
                i++
                val canHop = descriptor() ?: return false
                if (!canHop && peek() == '.') return false // no se salta desde un primitivo
            }
            return hops > 0 || !needHop
        }

        /** Consume un descriptor; devuelve si es de objeto/arreglo (se puede seguir) o null si es inválido. */
        fun descriptor(): Boolean? {
            var arr = false
            while (peek() == '[') { i++; arr = true }
            return when (peek()) {
                'Z', 'B', 'C', 'S', 'I', 'J', 'F', 'D' -> { i++; arr }
                'L' -> {
                    val e = s.indexOf(';', i)
                    if (e < i + 2) return null
                    if (!s.substring(i + 1, e).all { it.isLetterOrDigit() || it == '/' || it == '_' || it == '$' }) return null
                    i = e + 1
                    true
                }
                else -> null
            }
        }

        fun literal(): Boolean {
            for (w in arrayOf("true", "false", "null")) if (s.startsWith(w, i)) { i += w.length; return true }
            if (peek() == '"') {
                i++
                while (i < s.length && s[i] != '"') { if (s[i] == '\\') i++; i++ }
                if (i >= s.length) return false
                i++
                return true
            }
            val st = i
            if (peek() == '-') i++
            val d = i
            while (peek() in '0'..'9') i++
            return i > d && s.substring(st, i).toLongOrNull() != null
        }
    }
}
