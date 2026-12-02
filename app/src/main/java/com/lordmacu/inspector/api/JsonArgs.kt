package com.lordmacu.inspector.api

/** Argumento de una llamada, tal como lo escribió quien llama (JSON). */
sealed interface JsonValue {
    data class JInt(val v: Long) : JsonValue
    data class JDec(val v: Double) : JsonValue
    data class JStr(val v: String) : JsonValue
    data class JBool(val v: Boolean) : JsonValue
    data object JNull : JsonValue
    /** `{"ref":"#12"}` o `{"ref":"Clase@hash"}`: un objeto vivo de la app (nunca texto). */
    data class JRef(val v: String) : JsonValue
}

/** Fallo de la API con mensaje para el usuario (en español). */
class ApiException(msg: String) : Exception(msg)

/** Lector mínimo de un arreglo JSON de escalares (números, texto, bool, null); nada anidado. */
object JsonArgs {
    const val MAX_ARGS = 32
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private val REF = Regex("\\{\\s*\"ref\"\\s*:\\s*\"([^\"\\\\]{1,320})\"\\s*\\}")
    private const val HELP = "Los argumentos van como un arreglo JSON, por ejemplo [2, 3] o [\"texto\", true, null]"

    private fun bad(why: String): Nothing = throw ApiException("Argumentos inválidos: $why. $HELP")

    fun parse(text: String): List<JsonValue> {
        val s = text.trim()
        if (s.isEmpty() || s[0] != '[') bad("no es un arreglo")
        var i = 1
        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        val out = ArrayList<JsonValue>()
        ws()
        if (i < s.length && s[i] == ']') {
            i++
        } else {
            while (true) {
                ws()
                if (i >= s.length) bad("falta el cierre ']'")
                if (out.size >= MAX_ARGS) throw ApiException("Demasiados argumentos (máx. $MAX_ARGS)")
                val (v, next) = value(s, i)
                out += v
                i = next
                ws()
                if (i >= s.length) bad("falta el cierre ']'")
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; break }
                bad("se esperaba ',' o ']' en la posición $i")
            }
        }
        ws()
        if (i != s.length) bad("sobra texto tras el ']'")
        return out
    }

    private fun value(s: String, start: Int): Pair<JsonValue, Int> {
        val c = s[start]
        return when {
            c == '"' -> string(s, start)
            s.startsWith("true", start) && boundary(s, start + 4) -> JsonValue.JBool(true) to start + 4
            s.startsWith("false", start) && boundary(s, start + 5) -> JsonValue.JBool(false) to start + 5
            s.startsWith("null", start) && boundary(s, start + 4) -> JsonValue.JNull to start + 4
            c == '-' || c in '0'..'9' -> {
                val m = NUMBER.find(s, start)?.takeIf { it.range.first == start } ?: bad("número mal escrito en la posición $start")
                val t = m.value
                if (!boundary(s, start + t.length)) bad("número mal escrito en la posición $start")
                val v = if (m.groupValues[2].isEmpty() && m.groupValues[3].isEmpty()) {
                    JsonValue.JInt(t.toLongOrNull() ?: bad("el número $t no cabe en un long"))
                } else {
                    val d = t.toDouble()
                    if (d.isNaN() || d.isInfinite()) bad("el número $t es demasiado grande")
                    JsonValue.JDec(d)
                }
                v to start + t.length
            }
            c == '{' -> ref(s, start)
            c == '[' -> bad("no se admiten arreglos ni objetos dentro de los argumentos (usa #n o Clase@hash para un objeto)")
            else -> bad("valor no reconocido en la posición $start")
        }
    }

    private fun ref(s: String, start: Int): Pair<JsonValue, Int> {
        val m = REF.find(s, start)?.takeIf { it.range.first == start } ?: bad("un objeto debe escribirse {\"ref\":\"#12\"} o {\"ref\":\"Clase@hash\"}")
        val r = m.groupValues[1]
        if (!ArgParser.isHandleRef(r)) bad("la referencia $r no es #n ni Clase@hash")
        return JsonValue.JRef(r) to start + m.value.length
    }

    private fun boundary(s: String, i: Int) = i >= s.length || s[i] in " \t\r\n,]"

    private fun string(s: String, start: Int): Pair<JsonValue, Int> {
        val sb = StringBuilder()
        var i = start + 1
        while (true) {
            if (i >= s.length) bad("texto sin cerrar")
            val c = s[i]
            if (c == '"') return JsonValue.JStr(sb.toString()) to i + 1
            if (c < ' ') bad("carácter de control dentro del texto")
            if (c != '\\') { sb.append(c); i++; continue }
            val e = s.getOrNull(i + 1) ?: bad("texto sin cerrar")
            when (e) {
                '"', '\\', '/' -> sb.append(e)
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000c')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'u' -> {
                    val h = s.substring(minOf(i + 2, s.length), minOf(i + 6, s.length))
                    if (h.length != 4 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) bad("secuencia \\u mal escrita")
                    sb.append(h.toInt(16).toChar())
                    i += 4
                }
                else -> bad("escape \\$e no válido")
            }
            i += 2
        }
    }
}
