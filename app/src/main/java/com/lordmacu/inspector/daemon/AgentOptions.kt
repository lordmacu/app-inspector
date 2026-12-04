package com.lordmacu.inspector.daemon

data class AgentOptions(
    val uid: Int,
    val process: String,
    val traceFromStart: Boolean,
    val include: List<String> = emptyList(),
    /** Excepciones: 0 apagado, 1 solo lanzamiento (por defecto del agente), 2 lanzamiento + dónde se atrapan (más lento). */
    val exc: Int = DEFAULT_EXC,
    /** Archivo de arranque que copió inspectord (`cfg=`; la ruta no lleva `;`): ganchos e inc/exc ya traducidos. */
    val cfg: String? = null,
    /** Captura TLS nativa (`nativetls=1`, solo logcat por ahora). */
    val nativeTls: Boolean = false,
    /** Incluir el hilo principal (UI) en la traza (`main=1`); por defecto no: trazarlo satura la UI y dispara ANR. */
    val traceMain: Boolean = false,
    /** Abre el depurador del WebView en el proceso (`webviewdbg=1`). */
    val webviewDbg: Boolean = false,
    /** Captura de claro por GOT en este módulo (`memcap=<módulo>`): memcpy/memmove → tubería `net`. Vacío = apagado. */
    val memCap: String = "",
) {
    fun encode(): String = "uid=$uid;proc=$process;trace=${if (traceFromStart) 1 else 0}" +
        (if (exc == DEFAULT_EXC) "" else ";exc=$exc") +
        (if (include.isEmpty()) "" else ";inc=" + include.joinToString(",")) +
        (if (cfg == null) "" else ";cfg=$cfg") +
        (if (nativeTls) ";nativetls=1" else "") +
        (if (traceMain) ";main=1" else "") +
        (if (webviewDbg) ";webviewdbg=1" else "") +
        (if (memCap.isEmpty()) "" else ";memcap=$memCap")

    companion object {
        const val MAX_INCLUDE = 32
        const val DEFAULT_EXC = 1
        fun validExc(v: Int): Boolean = v in 0..2

        /** `--exc <n>` de la CLI: 0, 1 o 2; null si falta o no vale. */
        fun parseExc(s: String?): Int? = s?.toIntOrNull()?.takeIf { validExc(it) }
        private val PREFIX = Regex("^[A-Za-z0-9_.$]{1,128}$")

        /** Prefijos que viajan dentro del wrap script (entre comillas simples): solo este alfabeto. */
        fun validInclude(p: List<String>): Boolean = p.size <= MAX_INCLUDE && p.all { PREFIX.matches(it) }

        private val MODULE = Regex("^[A-Za-z0-9_.+-]{1,128}$")  // nombre de .so: sin ';' ni espacios (van en el string de opciones)

        /** `memcap=<módulo>`: vacío (apagado) o un nombre de módulo seguro. */
        fun validMemCap(s: String): Boolean = s.isEmpty() || MODULE.matches(s)
    }
}
