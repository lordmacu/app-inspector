package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.Deobfuscator

data class StateTarget(val classSig: String, val field: String, val sig: String)

/** [target] null = no hay línea y la UI puede mostrar [reason]. */
data class StatePlan(val target: StateTarget?, val reason: String? = null)

object StatePlanner {
    const val NOT_FOUND = "Campo no encontrado en el mapping"

    /** Real → ofuscado con [d]; clase fuera del mapping = nombres reales y firma vacía. */
    fun plan(w: StateWatch, d: Deobfuscator?): StatePlan {
        w.error()?.let { return StatePlan(null, it) }
        val real = "L" + w.realClass.replace('.', '/') + ";"
        val obfClass = d?.obfClass(real) ?: return StatePlan(StateTarget(real, w.field, ""))
        if (w.field == "*") return StatePlan(StateTarget(obfClass, "*", ""))
        val f = d.obfFieldNamed(real, w.field) ?: return StatePlan(null, NOT_FOUND)
        return StatePlan(StateTarget(obfClass, f.name, f.type))
    }

    fun cfgLine(t: StateTarget): String = "${t.classSig}|${t.field}|${t.sig}|"
}
