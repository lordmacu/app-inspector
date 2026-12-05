package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.HookLine

/** [reason] != null = no hay líneas y la UI puede mostrar por qué. */
data class CapturePlan(val lines: List<String>, val reason: String? = null)

object CapturePlanner {
    const val NOT_FOUND = "Método no encontrado en el mapping"

    fun lines(c: CaptureConfig, d: Deobfuscator?): List<String> = plan(c, d).lines

    /**
     * Líneas `capture` de [c]: real → ofuscado con [d]. Sin firma, una línea por nombre ofuscado distinto, con `*`; si R8 usó
     * ese nombre ofuscado también para otro método real de la clase, una línea por firma exacta (para no capturar métodos ajenos).
     * Clase fuera del mapping = nombres reales; clase mapeada sin ese método = sin líneas y con [CapturePlan.reason].
     * [name] permite a [planAll] dar nombres de gancho únicos.
     */
    fun plan(c: CaptureConfig, d: Deobfuscator?, name: String = c.hookName()): CapturePlan {
        c.error()?.let { return CapturePlan(emptyList(), it) }
        val real = "L" + c.realClass.replace('.', '/') + ";"
        val out = LinkedHashSet<String>()
        var reason: String? = null
        if (c.predicate || d == null || d.obfClass(real) == null) out.add(c.line(real, c.realMethod, c.realSig, name))
        else if (c.realSig == null) {
            val ms = d.obfMethods(real, c.realMethod)
            for (m in ms) {
                val shared = d.realMethodsNamed(m.classSig, m.name).any { it.name != c.realMethod }
                out.add(if (shared) c.line(m.classSig, m.name, m.sig, name) else c.line(m.classSig, m.name, null, name))
            }
            if (ms.isEmpty()) reason = NOT_FOUND
        } else {
            val m = d.obfMethod(real, c.realMethod, c.realSig)
            if (m == null) reason = NOT_FOUND else out.add(c.line(m.classSig, m.name, m.sig, name))
        }
        val lines = out.filter { HookLine.isValid(it) }
        return CapturePlan(lines, reason ?: if (lines.isEmpty()) "La línea de captura no es válida" else null)
    }

    /** Planes de varias configuraciones (sin repetir clase+método+firma, gana la última) con nombres de gancho únicos. */
    fun planAll(list: List<CaptureConfig>, d: Deobfuscator?): List<Pair<CaptureConfig, CapturePlan>> {
        val names = hookNames(list)
        return list.associateBy { it.key }.values.map { c -> c to plan(c, d, names.getValue(c.key)) }
    }

    /** Nombre de gancho único de cada configuración (por [CaptureConfig.key]); la UI lo usa para casar los contadores en vivo. */
    fun hookNames(list: List<CaptureConfig>): Map<String, String> {
        val uniq = list.associateBy { it.key }.values.toList()
        val count = uniq.groupingBy { it.hookName() }.eachCount()
        return uniq.associate { c ->
            val n = c.hookName()
            c.key to if (count.getValue(n) > 1 && c.realSig == null) n + "_" + CaptureConfig.shortHash(c.key) else n
        }
    }
}
