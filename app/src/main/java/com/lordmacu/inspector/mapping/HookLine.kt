package com.lordmacu.inspector.mapping

/**
 * Espejo en Kotlin de la gramática de ganchos del agente (spec 8e.1):
 * `<clase>|<método>|<firma>|<categoría>|<nombre>|<pasos de entrada>|<pasos de retorno>`.
 * Entrada: `this`, `id`, `argN`, `(this|argN)(.campo:tipo){1,3}`. Retorno: solo `ret` e `id`.
 * Categoría `capture`: firma `*` o descriptor, pasos `this*n`, `argN*n`, `args*n` (entrada) y `ret*n` (retorno), n 1-8,
 * y una 8.ª columna opcional de opciones (`nodos=`, `campos=`, `elems=`, `bytes=`, `ms=`, `porSeg=`, `rafaga=`, `off`, `nostack`).
 * Categoría `state` (contenedores estándar): solo pasos de entrada (la 7.ª columna vacía).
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
    private val CAPTURE_NAME = Regex("[A-Za-z][A-Za-z0-9_.]*") // `cap.Sesion.iniciar`: el nombre lleva la clase real
    private val STATERET_NAME = Regex("[A-Za-z_\$][A-Za-z0-9_\$.@]*") // `paquete.Clase.metodo@return`: id real de la vigilancia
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
        if (f.size == 7 || f.size == 8 && f[3] == "capture") return isValidFields(f) else return false
    }

    private fun isValidFields(f: List<String>): Boolean {
        if (!CLASS.matches(f[0]) || !METHOD.matches(f[1]) || !CATEGORY.matches(f[3])) return false
        val capture = f[3] == "capture"
        if (!(if (capture) CAPTURE_NAME else if (f[3] == "stateret") STATERET_NAME else NAME).matches(f[4])) return false
        if (capture) return captureValid(f)
        if (f[3] == "state" && f[6].isNotEmpty()) return false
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
    // Rangos máximos de las opciones de `capture` (spec 8b.1 punto 9); el mínimo de todas es 1.
    private val OPTION_MAX = mapOf(
        "nodos" to 1024, "campos" to 512, "elems" to 256, "bytes" to 60_000, "ms" to 20, "porSeg" to 1000, "rafaga" to 1000,
    )

    private fun captureValid(f: List<String>): Boolean {
        val params = if (f[2] == "*") null else params(f[2]) ?: return false
        if (params != null && params.size > MAX_PARAMS) return false
        val entry = if (f[5].isEmpty()) emptyList() else f[5].split(',')
        val ret = if (f[6].isEmpty()) emptyList() else f[6].split(',')
        if (entry.size > MAX_STEPS || ret.size > MAX_STEPS) return false
        if (!entry.all { copyStep(it, params) } || !ret.all { copyStep(it, null, ret = true) }) return false
        if (f.size == 8) {
            if (f[7].isEmpty()) return false
            for (o in f[7].split(',')) {
                if (o == "off" || o == "nostack") continue
                val kv = o.split('=')
                val max = OPTION_MAX[kv[0]] ?: return false
                val v = kv.getOrNull(1)?.takeIf { kv.size == 2 && it.isNotEmpty() && it.all { c -> c in '0'..'9' } && it.length <= 6 }
                    ?.toIntOrNull() ?: return false
                if (v !in 1..max) return false
            }
        }
        return true
    }

    /** `this*n`, `argN*n`, `args*n` (entrada; `argN` se valida contra [params] si hay firma) o `ret*n` (retorno). */
    private fun copyStep(s: String, params: List<String>?, ret: Boolean = false): Boolean {
        val p = s.split('*')
        // la profundidad es UN dígito 1..8 (hookspec.cpp; `this*01` es inválido)
        if (p.size != 2 || p[1].length != 1 || p[1][0] !in '1'..'8') return false
        val o = p[0]
        if (ret) return o == "ret"
        if (o == "this" || o == "args") return true
        val digits = o.removePrefix("arg")
        if (!o.startsWith("arg") || digits.isEmpty() || !digits.all { it in '0'..'9' } || digits.length > 1 && digits[0] == '0') return false
        val n = digits.toIntOrNull() ?: return false
        return n <= MAX_ARG && (params == null || n < params.size)
    }
}
