package com.lordmacu.inspector.daemon

/** Lo que el daemon fija al arrancar sobre el Inspector instalado; si cambia, el daemon debe cerrarse (service.sh re-verifica). */
data class TrustSnapshot(val uid: Int?, val apkPath: String?, val apkMtime: Long?) {
    /** false si falta algo (desinstalado) o difiere de [base]. */
    fun stillTrusted(base: TrustSnapshot): Boolean = uid != null && apkPath != null && apkMtime != null && this == base

    companion object {
        fun read(shell: Shell): TrustSnapshot {
            val apk = shell.run("pm", "path", "com.lordmacu.inspector").out.trim().lineSequence().firstOrNull()
                ?.removePrefix("package:")?.takeIf { it.startsWith("/") }
            return TrustSnapshot(
                shell.run("stat", "-c", "%u", InspectorDaemon.DATA_DIR).out.trim().toIntOrNull(),
                apk,
                apk?.let { shell.run("stat", "-c", "%Y", it).out.trim().toLongOrNull() },
            )
        }
    }
}
