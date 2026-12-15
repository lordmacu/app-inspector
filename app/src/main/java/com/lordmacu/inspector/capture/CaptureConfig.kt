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
     * Nombre del gancho: `cap.<ClaseCorta>.<método>.h<16 hex>`, solo con los caracteres que admite la gramática. El sufijo (hash SHA-256
     * de clase+método+firma, SIEMPRE, también sin firma) separa clases con el mismo nombre simple y sobrecargas, y hace verificable de qué
     * clase es un gancho. Lleva una marca (`.h`, tras un punto) que un nombre pelado no puede contener: un pelado `cap.Clase.método` no
     * tiene más puntos tras la clase corta (clase y método sin puntos), así que ni un método llamado como un hash lo imita.
     * Un nombre sin la marca solo existe en sesiones viejas y no se puede atribuir a una clase.
     */
    fun hookName(): String = baseName() + SUFFIX_MARK + keyHash(key)

    /** `cap.<ClaseCorta>.<método>` sin sufijo (lo que llevaban los ganchos de sesiones viejas y el prefijo de los actuales). */
    fun baseName(): String = (if (predicate) PREDICATE_PREFIX else "cap.") + (realClass.substringAfterLast('.') + "." + realMethod).replace(Regex("[^A-Za-z0-9_.]"), "_")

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
        const val SUFFIX_MARK = ".h"
        /** Sufijo reconocible de un nombre de gancho actual (marca + 16 hex). */
        val SUFFIX = Regex("\\.h[0-9a-f]{16}$")
        /** 64 bits del SHA-256 de la clave: resistente a colisiones entre clases con el mismo nombre simple. */
        fun keyHash(s: String): String = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        fun shortHash(s: String): String = Integer.toHexString(s.hashCode()).padStart(8, '0').take(6)

        /** Sufijo de variante de hash: actual `.h<16hex>` o legacy `_<6hex>`. */
        val HASH_SUFFIX = Regex("(\\.h[0-9a-f]{16}|_[0-9a-f]{6})$")
        private fun san(s: String) = s.replace(Regex("[^A-Za-z0-9_.]"), "_")

        fun isHashVariant(hook: String, base: String) = hook.startsWith(base) && HASH_SUFFIX.matches(hook.substring(base.length))

        /** Matching laxo: nombre de gancho pegado, `Clase.método` o solo método; tolera el sufijo de hash. */
        fun hookMatches(hook: String, query: String): Boolean {
            if (query.startsWith("cap.") || query.startsWith(PREDICATE_PREFIX)) return hook == query || isHashVariant(hook, query)
            val body = hook.removePrefix(PREDICATE_PREFIX).removePrefix("cap.")
            val stripped = body.replace(HASH_SUFFIX, "")
            // último recurso: fragmento del nombre real (clase corta + método), sin distinguir mayúsculas
            fun frag() = query.isNotEmpty() && stripped.contains(query, ignoreCase = true)
            if (query.contains('.')) {
                val want = san(query.substringBeforeLast('.').substringAfterLast('.') + "." + query.substringAfterLast('.'))
                return body == want || stripped == want || frag()
            }
            val m = body.substringAfter('.'); val want = san(query)
            return m == want || m.replace(HASH_SUFFIX, "") == want || frag()
        }
    }
}
