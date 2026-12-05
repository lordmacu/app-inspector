package com.lordmacu.inspector.memory

/** Un gancho nativo a pre-armar: módulo + localización (símbolo/patrón/0xADDR/+0xOFF), su --dump, hw y máx. de disparos. */
data class NativeHookConfig(
    val module: String, val loc: String, val dump: String = "", val hw: Boolean = false, val maxHits: Int = 1,
) {
    /** Dos con la misma clave son el mismo gancho (la última gana). */
    val key: String get() = "$module|$loc"

    /** Mensaje en español si no se puede guardar; null si está bien. El tab separa campos en el store. */
    fun error(): String? = when {
        module.isBlank() || loc.isBlank() -> "Indica el módulo y la localización"
        listOf(module, loc, dump).any { s -> s.any { it == '\t' || it == '\n' || it == '\r' } } ->
            "El módulo, la localización o el dump no pueden llevar tabulador ni saltos de línea"
        else -> null
    }

    fun clamped() = copy(maxHits = maxHits.coerceIn(1, 65535))

    /** Línea del archivo de arranque (tras `nhook `), o null si algún campo lleva `|` (no codificable con este separador). */
    fun cfgLine(): String? {
        if (listOf(module, loc, dump).any { '|' in it }) return null
        return "$module|$loc|$dump|${if (hw) 1 else 0}|$maxHits"
    }
}
