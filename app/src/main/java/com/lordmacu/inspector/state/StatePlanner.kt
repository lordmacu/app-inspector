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
        val fs = d.obfFieldsNamed(real, w.field)
        // Sin tipo en la vigilancia no hay cómo elegir entre campos de igual nombre real: se avisa en vez de adivinar.
        val f = fs.singleOrNull() ?: return StatePlan(null, if (fs.isEmpty()) NOT_FOUND
            else "Campo ambiguo en el mapping: ${fs.size} campos ${w.field} (${fs.joinToString { "${it.name}: ${it.type}" }}); vigila ${w.realClass}.* para verlos todos")
        return StatePlan(StateTarget(obfClass, f.name, f.type))
    }

    /** `Lx/Y;|campo|firma|` (4a columna vacía), o `…|full` con [full] (sin recorte de 4096). */
    fun cfgLine(t: StateTarget, full: Boolean = false): String = "${t.classSig}|${t.field}|${t.sig}|" + if (full) "full" else ""
}
