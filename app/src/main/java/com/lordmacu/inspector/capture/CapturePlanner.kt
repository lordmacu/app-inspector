package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.HookLine

object CapturePlanner {
    /**
     * Líneas `capture` de [c]: real → ofuscado con [d]. Sin firma, una línea por nombre ofuscado distinto (sobrecargas que R8
     * renombró distinto); clase fuera del mapping = nombres reales; clase mapeada sin ese método = ninguna línea.
     * Configuración sin pasos o línea que no pasa [HookLine.isValid] = ninguna.
     */
    fun lines(c: CaptureConfig, d: Deobfuscator?): List<String> {
        if (c.error() != null) return emptyList()
        val real = "L" + c.realClass.replace('.', '/') + ";"
        val out = LinkedHashSet<String>()
        if (d == null || d.obfClass(real) == null) out.add(c.line(real, c.realMethod, c.realSig))
        else if (c.realSig == null) for (m in d.obfMethods(real, c.realMethod)) out.add(c.line(m.classSig, m.name, null))
        else d.obfMethod(real, c.realMethod, c.realSig)?.let { out.add(c.line(it.classSig, it.name, it.sig)) }
        return out.filter { HookLine.isValid(it) }
    }
}
