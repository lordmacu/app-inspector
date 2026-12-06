package com.lordmacu.inspector.capture

/** Qué objetos capturar de un método (nombres reales) y con qué topes; [CapturePlanner] lo pasa a líneas `capture`. */
data class CaptureConfig(
    val realClass: String, val realMethod: String, val realSig: String? = null /* null = todas las sobrecargas */,
    val depth: Int = 3, val copyThis: Boolean = true, val copyArgs: Boolean = true, val copyRet: Boolean = true,
    val perSec: Int = 1000, val burst: Int = 1000, val nodes: Int = 128, val bytes: Int = 16384, val ms: Int = 2,
    val on: Boolean = true,
    /** Armada por `capture --returns` (predicado): su gancho se llama `capp.…` y el agente/AutoBrake la aíslan del freno global. */
    val predicate: Boolean = false,
    /** Graba la pila Java (16 llamadores) en cada disparo (copia `stack`); false = opción `nostack`. */
    val stack: Boolean = true,
) {
    /** Identidad de la configuración: dos con la misma clave son la misma captura. */
    val key: String get() = "$realClass|$realMethod|${realSig ?: "*"}"

    /** Mensaje en español si no se puede capturar nada con esta configuración. */
    fun error(): String? = when {
        realClass.isBlank() || realMethod.isBlank() || listOf(realClass, realMethod, realSig ?: "").any { s -> s.any { it == '|' || it == ',' || it < ' ' } } ->
            "Nombre de clase, método o firma inválido (no puede llevar |, coma ni saltos de línea)"
        !copyThis && !copyArgs && !copyRet -> "Elige al menos this, argumentos o retorno"
        else -> null
    }

    /** Los topes dentro de los rangos de la gramática (spec 8b.1). */
    fun clamped() = copy(
        depth = depth.coerceIn(1, 8), perSec = perSec.coerceIn(1, 1000), burst = burst.coerceIn(1, 1000),
        nodes = nodes.coerceIn(1, 1024), bytes = bytes.coerceIn(1, 60_000), ms = ms.coerceIn(1, 20),
    )

    /**
     * Nombre del gancho: `cap.<ClaseCorta>.<método>`, solo con los caracteres que admite la gramática. Con firma exacta lleva un
     * sufijo corto (hash de clase+método+firma) para no pisar a otra sobrecarga; [CapturePlanner.planAll] lo hace único entre varias.
     */
    fun hookName(): String {
        val base = (if (predicate) PREDICATE_PREFIX else "cap.") + san(realClass.substringAfterLast('.') + "." + realMethod)
        return if (realSig == null) base else base + "_" + shortHash(key)
    }

    /** Línea para la clase/método/firma (ya ofuscados o reales) dados; `*` si [sig] es null. */
    fun line(classSig: String, method: String, sig: String?, name: String = hookName()): String {
        val c = clamped()
        val entry = listOfNotNull("this*${c.depth}".takeIf { copyThis }, "args*${c.depth}".takeIf { copyArgs }).joinToString(",")
        val ret = if (copyRet) "ret*${c.depth}" else ""
        val opts = "nodos=${c.nodes},campos=64,elems=32,bytes=${c.bytes},ms=${c.ms},porSeg=${c.perSec},rafaga=${c.burst}" + (if (on) "" else ",off") + (if (stack) "" else ",nostack")
        return "$classSig|$method|${sig ?: "*"}|capture|$name|$entry|$ret|$opts"
    }

    /** Línea con los nombres reales (sin mapping). */
    fun defaultLine() = line("L" + realClass.replace('.', '/') + ";", realMethod, realSig)

    companion object {
        /** Prefijo del nombre de gancho de las capturas de predicado (ruling R2: agente y Kotlin las reconocen por él). */
        const val PREDICATE_PREFIX = "capp."
        private fun san(s: String) = s.replace(Regex("[^A-Za-z0-9_.]"), "_")
        private val SUFFIX = Regex("_[0-9a-f]{6}$")

        /** ¿El gancho [hook] (`cap.`/`capp.` + corta.método[_hash]) corresponde a [query] (nombre de gancho, `Clase.método` o solo método)? */
        /** ¿[hook] es [base] más un sufijo de hash de sobrecarga (`_` + 6 hex)? */
        fun isHashVariant(hook: String, base: String) = hook.startsWith(base + "_") && SUFFIX.matches(hook.substring(base.length))

        fun hookMatches(hook: String, query: String): Boolean {
            if (query.startsWith("cap.") || query.startsWith("capp.")) return hook == query || (hook.startsWith(query + "_") && SUFFIX.matches(hook.substring(query.length)))
            val body = hook.removePrefix(PREDICATE_PREFIX).removePrefix("cap.")
            if ('.' in query) {
                val want = san(query.substringBeforeLast('.').substringAfterLast('.') + "." + query.substringAfterLast('.'))
                return body == want || body.replace(SUFFIX, "") == want  // el nombre literal primero; el sufijo _hhhhhh solo es hash de sobrecarga si no
            }
            val m = body.substringAfter('.')
            return m == san(query) || m.replace(SUFFIX, "") == san(query)
        }

        fun shortHash(s: String): String = Integer.toHexString(s.hashCode()).padStart(8, '0').take(6)
    }
}
