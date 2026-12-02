package com.lordmacu.inspector.daemon

object PackageGuard {
    private val RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val SUFFIX = Regex("^[A-Za-z0-9_]+$")
    fun isValidName(pkg: String): Boolean = RE.matches(pkg)

    /** Proceso de [pkg]: el paquete, `pkg:sufijo` o un nombre de paquete válido (android:process absoluto); ≤ 127. */
    fun isValidProcessName(pkg: String, name: String): Boolean =
        name.length <= 127 && (isValidName(name) ||
            (name.startsWith("$pkg:") && SUFFIX.matches(name.substring(pkg.length + 1))))

    /** Nombre de proceso sin conocer el paquete (para leer el registro). */
    fun isValidAnyProcess(name: String): Boolean {
        val i = name.indexOf(':')
        return if (i < 0) name.length <= 127 && isValidName(name)
        else isValidProcessName(name.substring(0, i), name)
    }
}
