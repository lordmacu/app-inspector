package com.lordmacu.inspector.intervene

/** Un punto de parada a pre-armar: método (Clase.método), firma opcional, línea (-1 = entrada), flags, timeout y condición. */
data class BpConfig(
    val method: String, val sig: String? = null, val line: Int = -1, val once: Boolean = false,
    val main: Boolean = false, val timeoutS: Int = 0, val cond: String = "",
) {
    /** Dos con la misma clave son el mismo breakpoint (la última gana). */
    val key: String get() = "$method|${sig ?: "*"}|$line"

    /** Mensaje en español si no se puede guardar; null si está bien. El tab separa campos en el store. */
    fun error(): String? = when {
        method.isBlank() || '.' !in method -> "Método inválido (como Clase.método)"
        listOf(method, sig ?: "", cond).any { s -> s.any { it == '\t' || it == '\n' || it == '\r' } } ->
            "El método, la firma o la condición no pueden llevar tabulador ni saltos de línea"
        else -> null
    }

    fun clamped() = copy(line = if (line >= 1) line else -1, timeoutS = timeoutS.coerceIn(0, 600))

    /**
     * Línea del archivo de arranque (tras `bp `) con el método ya en nombres del dex: `Lclase;|método|firma|línea|flags|timeoutMs|condición`
     * (la condición va al final: puede llevar `|`; flags bit0=once, bit1=main). null si el método resuelto lleva `|`.
     */
    fun cfgLine(m: ResolvedMethod): String? {
        if (listOf(m.classSig, m.name, m.sig).any { '|' in it }) return null
        return "${m.classSig}|${m.name}|${m.sig}|$line|${(if (once) 1 else 0) or (if (main) 2 else 0)}|${timeoutS * 1000}|$cond"
    }

    fun spec(m: ResolvedMethod) = BreakpointSpec(m.classSig, m.name, m.sig, line, once, main, timeoutS * 1000, cond)

    companion object {
        /** Tope de pre-armados por app (el del store y el del agente, kLaunchMaxBps). */
        const val MAX_PREARM = 64
        /** Id que el agente da al i-ésimo bp del archivo de arranque (prearmBpId en launchcfg.h): desde arriba, fuera de los del repo. */
        fun prearmId(i: Int) = 0xFFFF - i
    }
}
