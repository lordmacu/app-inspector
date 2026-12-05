package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.FilterSet

/**
 * Archivo de arranque que el agente lee con `cfg=`: `hook <línea>`, `inc <p>`, `exc <p>`, ya traducidos. Viaja dentro del
 * pedido `launch` a `inspectord` (DaemonClient.launch), que escribe su propia copia y la borra al terminar: nada queda en
 * disco entre lanzamientos. `allow intervene` (permiso por app, apagado por defecto) también cuenta como algo que decir.
 * `frameworks on`: el agente enciende la categoría `state` (contenedores) en VMInit, antes de armar los presets del cfg. null = nada que decir (se lanza sin `cfg=`).
 */
object LaunchConfigWriter {
    fun text(lines: List<String>, filters: FilterSet?, allowIntervene: Boolean = false, allowCall: Boolean = false,
        watches: List<String> = emptyList(), frameworks: Boolean = false,
        nativeHooks: List<String> = emptyList(), breakpoints: List<String> = emptyList()): String? {
        // Una línea es un registro: se descartan las que traen saltos (no deberían existir).
        fun ok(s: String) = '\n' !in s && '\r' !in s
        val out = listOf("allow call").filter { allowCall } +
            (if (allowIntervene) listOf("allow intervene") else emptyList()) + lines.filter(::ok).map { "hook $it" } +
            filters?.include.orEmpty().filter(::ok).map { "inc $it" } + filters?.exclude.orEmpty().filter(::ok).map { "exc $it" } +
            watches.filter(::ok).map { "watch $it" } + listOf("frameworks on").filter { frameworks } +
            nativeHooks.filter(::ok).map { "nhook $it" } + breakpoints.filter(::ok).map { "bp $it" }
        return if (out.isEmpty()) null else out.joinToString("\n", postfix = "\n")
    }
}
