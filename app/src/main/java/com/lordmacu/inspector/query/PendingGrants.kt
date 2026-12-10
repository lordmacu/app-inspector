package com.lordmacu.inspector.query

enum class GrantKind(val label: String) { CALL("llamar"), INTERVENE("intervenir") }

/** Permisos por app: encender y apagar se aplican siempre de inmediato, también desde la PC (decisión del dueño). */
class GrantGate(private val apply: suspend (String, GrantKind, Boolean) -> Unit) {
    @Suppress("UNUSED_PARAMETER")
    suspend fun set(pkg: String, kind: GrantKind, on: Boolean, fromPc: Boolean) = apply(pkg, kind, on)
}
