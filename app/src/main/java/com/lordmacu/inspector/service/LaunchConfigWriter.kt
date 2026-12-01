package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.FilterSet
import java.io.File

/**
 * Archivo de arranque que `inspectord` entrega al agente (`cfg=`): `hook <línea>`, `inc <p>`, `exc <p>`, ya traducidos.
 * Sin nada que decir se borra el archivo (uno viejo no debe aplicarse a un lanzamiento nuevo).
 */
object LaunchConfigWriter {
    fun write(file: File, lines: List<String>, filters: FilterSet?) {
        // Una línea es un registro: se descartan las que traen saltos (no deberían existir).
        fun ok(s: String) = '\n' !in s && '\r' !in s
        val out = lines.filter(::ok).map { "hook $it" } +
            filters?.include.orEmpty().filter(::ok).map { "inc $it" } + filters?.exclude.orEmpty().filter(::ok).map { "exc $it" }
        if (out.isEmpty()) { file.delete(); return }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")  // el daemon nunca debe ver el archivo a medias
        tmp.writeText(out.joinToString("\n", postfix = "\n"))
        if (!tmp.renameTo(file)) { file.delete(); check(tmp.renameTo(file)) { "no se pudo escribir ${file.path}" } }
    }
}
