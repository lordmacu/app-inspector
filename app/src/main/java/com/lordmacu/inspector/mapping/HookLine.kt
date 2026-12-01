package com.lordmacu.inspector.mapping

/**
 * Espejo en Kotlin de la gramática de ganchos del agente (spec 8e.1):
 * `<clase>|<método>|<firma>|<categoría>|<nombre>|<pasos de entrada>|<pasos de retorno>`.
 * Entrada: `this`, `id`, `argN`, `(this|argN)(.campo:tipo){1,3}`. Retorno: solo `ret` e `id`.
 */
object HookLine {
    private const val MAX_STEPS = 8
    private const val MAX_ARG = 127
    private const val MAX_PARAMS = 255
    private const val CLS = "L[^;|.\\[ ,/]+(?:/[^;|.\\[ ,/]+)*;" // sin `/` al principio ni al final
    private val CLASS = Regex(CLS)
    private val METHOD = Regex("<init>|<clinit>|[A-Za-z_\$][A-Za-z0-9_\$-]*") // `-` en nombres Kotlin (`getX-impl`, `\$r8\$lambda\$…-KCd`)
    private val TYPE = Regex("\\[*(?:[BCDFIJSZ]|$CLS)")
    private val CATEGORY = Regex("[a-z][a-z0-9_]*")
    private val NAME = Regex("[a-z][a-z0-9_.]*")
    private val FIELD = Regex("[A-Za-z_\$][A-Za-z0-9_\$]*:(\\[*(?:[BCDFIJSZ]|$CLS))")
    private val SIG = Regex("\\((.*)\\)(.+)")

    /** Parámetros de un descriptor de método, o null si está mal formado. */
    internal fun params(sig: String): List<String>? {
        val m = SIG.matchEntire(sig) ?: return null
        if (!TYPE.matches(m.groupValues[2]) && m.groupValues[2] != "V") return null
        val out = ArrayList<String>(); var rest = m.groupValues[1]
        while (rest.isNotEmpty()) {
            val t = TYPE.find(rest)?.takeIf { it.range.first == 0 } ?: return null
            out.add(t.value); rest = rest.substring(t.value.length)
        }
        return out
    }

    fun isValid(line: String): Boolean {
        if (line.any { it < ' ' }) return false // NUL y controles: el agente los rechaza igual (cortarían sus cadenas)
        val f = line.split('|')
        if (f.size != 7) return false
        if (!CLASS.matches(f[0]) || !METHOD.matches(f[1]) || !CATEGORY.matches(f[3]) || !NAME.matches(f[4])) return false
        val params = params(f[2]) ?: return false
        if (params.size > MAX_PARAMS) return false
        val entry = if (f[5].isEmpty()) emptyList() else f[5].split(',')
        val ret = if (f[6].isEmpty()) emptyList() else f[6].split(',')
        if (entry.size > MAX_STEPS || ret.size > MAX_STEPS) return false
        return entry.all { entryStep(it, params) } && ret.all { it == "ret" || it == "id" }
    }

    private fun entryStep(s: String, params: List<String>): Boolean {
        if (s == "this" || s == "id") return true
        val parts = s.split('.')
        val origin = parts[0]
        if (origin != "this") {
            if (!origin.startsWith("arg")) return false
            val digits = origin.substring(3)
            if (digits.isEmpty() || !digits.all { it in '0'..'9' } || digits.length > 1 && digits[0] == '0') return false
            val n = digits.toIntOrNull() ?: return false
            if (n >= params.size || n > MAX_ARG) return false
            if (parts.size == 1) return true
            if (params[n][0] != 'L' && params[n][0] != '[') return false // campos solo de un objeto
        }
        return parts.size in 2..4 && parts.drop(1).all { FIELD.matches(it) }
    }
}
