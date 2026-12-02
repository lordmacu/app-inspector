package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.FilterSet

/**
 * Archivo de arranque que el agente lee con `cfg=`: `hook <línea>`, `inc <p>`, `exc <p>`, ya traducidos. Viaja dentro del
 * pedido `launch` a `inspectord` (DaemonClient.launch), que escribe su propia copia y la borra al terminar: nada queda en
 * disco entre lanzamientos. null = nada que decir (se lanza sin `cfg=`).
 */
object LaunchConfigWriter {
    fun text(lines: List<String>, filters: FilterSet?, allowCall: Boolean = false): String? {
        // Una línea es un registro: se descartan las que traen saltos (no deberían existir).
        fun ok(s: String) = '\n' !in s && '\r' !in s
        val out = listOf("allow call").filter { allowCall } + lines.filter(::ok).map { "hook $it" } +
            filters?.include.orEmpty().filter(::ok).map { "inc $it" } + filters?.exclude.orEmpty().filter(::ok).map { "exc $it" }
        return if (out.isEmpty()) null else out.joinToString("\n", postfix = "\n")
    }
}
