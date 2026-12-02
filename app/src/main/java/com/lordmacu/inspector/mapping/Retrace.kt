package com.lordmacu.inspector.mapping

/** [file] = `fileName` del mapping (`Validador.kt`) o, sin él, el nombre simple de la clase externa. */
data class RetracedFrame(val cls: String, val method: String, val file: String, val line: Int?, val ambiguous: Boolean)

object Retrace {
    private fun simple(cls: String) = cls.substringAfterLast('.').substringBefore('$')

    private fun frame(d: Deobfuscator?, cls: String, method: String, line: Int?, amb: Boolean) =
        RetracedFrame(cls, method, d?.sourceFile(cls) ?: simple(cls), line, amb)

    fun frames(d: Deobfuscator, obfClassSig: String, obfMethod: String, line: Int?): List<RetracedFrame> {
        if (line != null && line > 0) {
            val r = d.frames(obfClassSig, obfMethod, line)
            if (r.isNotEmpty()) return r.map { frame(d, it.className, it.method, it.line, false) }
        }
        val c = d.candidates(obfClassSig, obfMethod)
        if (c.isEmpty()) { // clase o método fuera del mapping: se devuelve tal cual
            val cls = d.realClass(obfClassSig).removePrefix("L").removeSuffix(";").replace('/', '.')
            return listOf(frame(d, cls, obfMethod, line?.takeIf { it > 0 }, false))
        }
        return c.map { frame(d, it.className, it.method, null, c.size > 1) }
    }

    /** [methodText] = `a.b.c.m` (la clase termina en el último '.'); [line] ≤ 0 = sin línea. */
    fun fromHook(d: Deobfuscator?, methodText: String, line: Int, pc: Int = -1): List<RetracedFrame> {
        val dot = methodText.lastIndexOf('.')
        val cls = if (dot < 0) "" else methodText.substring(0, dot)
        val m = methodText.substring(dot + 1)
        if (d == null || cls.isEmpty()) return listOf(frame(null, cls, m, line.takeIf { it > 0 }, false))
        val sig = "L" + cls.replace('.', '/') + ";"
        // Sin tabla de líneas (R8 release) el mapping indexa por dex pc: se prueba con el pc si la línea no sirve.
        if (line <= 0 && pc >= 0) d.frames(sig, m, pc, rangedOnly = true).takeIf { it.isNotEmpty() }
            ?.let { r -> return r.map { frame(d, it.className, it.method, it.line, false) } }
        return frames(d, sig, m, line)
    }

    /** Un renglón por frame; los candidatos ambiguos son alternativas de UN frame: `a(A) | b(B) (ambiguo)`. */
    fun format(frames: List<RetracedFrame>): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < frames.size) {
            val f = frames[i]
            if (!f.ambiguous) { out += "${f.cls}.${f.method}(${f.file}${f.line?.takeIf { it > 0 }?.let { l -> ":$l" } ?: ""})"; i++; continue }
            var j = i
            while (j < frames.size && frames[j].ambiguous) j++
            out += frames.subList(i, j).joinToString(" | ", postfix = " (ambiguo)") { "${it.cls}.${it.method}(${it.file})" }
            i = j // los candidatos consecutivos son alternativas de UN frame; el orden de la pila se conserva
        }
        return out
    }
}
