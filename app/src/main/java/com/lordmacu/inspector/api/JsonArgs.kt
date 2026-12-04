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
    /** `{"bytes":"<base64>"}` / `{"hex":"…"}` → `byte[]`. */
    class JBytes(val v: ByteArray) : JsonValue
    /** `{"ints":[…]}` → `int[]`; `{"longs":[…]}` → `long[]`. */
    class JInts(val v: IntArray) : JsonValue
    class JLongs(val v: LongArray) : JsonValue
    /** `{"strings":["a","b"]}` → `String[]` (sin null dentro). */
    class JStrings(val v: List<String>) : JsonValue
}

/** Fallo de la API con mensaje para el usuario (en español). */
class ApiException(msg: String) : Exception(msg)

/** Lector mínimo de un arreglo JSON de escalares (números, texto, bool, null); nada anidado. */
object JsonArgs {
    const val MAX_ARGS = 32
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private val REF = Regex("\\{\\s*\"ref\"\\s*:\\s*\"([^\"\\\\]{1,320})\"\\s*\\}")
    /** Tope de un arreglo literal decodificado (el agente aplica el mismo). */
    const val MAX_ARRAY_BYTES = 1 shl 20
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
            c == '{' -> obj(s, start)
            c == '[' -> bad("un arreglo no va suelto: escríbelo {\"bytes\":\"<base64>\"}, {\"hex\":\"…\"}, {\"ints\":[…]}, {\"longs\":[…]} o {\"strings\":[…]}")
            else -> bad("valor no reconocido en la posición $start")
        }
    }

    private val KEY = Regex("\\{\\s*\"(ref|bytes|hex|ints|longs|strings)\"\\s*:\\s*")
    private val B64 = Regex("[A-Za-z0-9+/]*={0,2}")

    private fun obj(s: String, start: Int): Pair<JsonValue, Int> {
        val k = KEY.find(s, start)?.takeIf { it.range.first == start }
            ?: bad("un objeto debe escribirse {\"ref\":\"#12\"}, {\"bytes\":\"<base64>\"}, {\"hex\":\"…\"}, {\"ints\":[…]}, {\"longs\":[…]} o {\"strings\":[…]}")
        val key = k.groupValues[1]
        if (key == "ref") return ref(s, start)
        var i = k.range.last + 1
        val v: JsonValue = when (key) {
            "bytes", "hex" -> {
                if (i >= s.length || s[i] != '"') bad("\"$key\" lleva un texto entre comillas")
                val (str, next) = string(s, i)
                i = next
                val t = (str as JsonValue.JStr).v
                val raw = if (key == "hex") hexBytes(t) else base64Bytes(t)
                JsonValue.JBytes(raw)
            }
            else -> {
                if (i >= s.length || s[i] != '[') bad("\"$key\" lleva un arreglo [...]")
                i++
                val items = ArrayList<JsonValue>()
                while (true) {
                    while (i < s.length && s[i] in " \t\r\n") i++
                    if (i >= s.length) bad("falta el cierre ']' del arreglo")
                    if (s[i] == ']') { if (items.isEmpty()) { i++; break } else bad("coma de más en el arreglo") }
                    if (items.size >= MAX_ARRAY_BYTES / 4) throw ApiException("El arreglo \"$key\" tiene demasiados elementos")
                    val (e, n) = value(s, i)
                    items += e
                    i = n
                    while (i < s.length && s[i] in " \t\r\n") i++
                    if (i < s.length && s[i] == ',') { i++; continue }
                    if (i < s.length && s[i] == ']') { i++; break }
                    bad("se esperaba ',' o ']' en el arreglo")
                }
                when (key) {
                    "ints" -> JsonValue.JInts(IntArray(items.size) { n ->
                        (items[n] as? JsonValue.JInt)?.v?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt() ?: bad("\"ints\" solo admite enteros de 32 bits (elemento $n)")
                    })
                    "longs" -> JsonValue.JLongs(LongArray(items.size) { n ->
                        (items[n] as? JsonValue.JInt)?.v ?: bad("\"longs\" solo admite enteros (elemento $n)")
                    })
                    else -> JsonValue.JStrings(items.mapIndexed { n, e ->
                        (e as? JsonValue.JStr)?.v ?: bad("\"strings\" solo admite textos (elemento $n)")
                    }.also { l -> if (l.sumOf { it.length } > MAX_ARRAY_BYTES / 4) throw ApiException("El arreglo \"strings\" es demasiado grande") })
                }
            }
        }
        while (i < s.length && s[i] in " \t\r\n") i++
        if (i >= s.length || s[i] != '}') bad("falta el cierre '}' del objeto (solo lleva una clave)")
        return v to i + 1
    }

    private fun hexBytes(t: String): ByteArray {
        if (t.length % 2 != 0 || !t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) bad("\"hex\" necesita dígitos hexadecimales en pares")
        if (t.length / 2 > MAX_ARRAY_BYTES) throw ApiException("El arreglo de bytes pasa de ${MAX_ARRAY_BYTES / 1024} KiB")
        return ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun base64Bytes(t: String): ByteArray {
        if (!B64.matches(t) || t.length % 4 != 0) bad("\"bytes\" no es base64 válido")
        if (t.length / 4 * 3 > MAX_ARRAY_BYTES + 2) throw ApiException("El arreglo de bytes pasa de ${MAX_ARRAY_BYTES / 1024} KiB")
        return java.util.Base64.getDecoder().decode(t)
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
