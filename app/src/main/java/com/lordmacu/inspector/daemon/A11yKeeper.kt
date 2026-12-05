package com.lordmacu.inspector.daemon

import java.io.File

/**
 * Re-enciende el servicio de accesibilidad del Inspector cuando un force-stop o una reinstalación lo apagan (Android lo
 * quita de enabled_accessibility_services y sin él no hay @inspector.app: ni pantalla, ni árbol, ni consultas).
 * Solo si estaba encendido. Si desaparece con el Inspector vivo (mismo pid) lo apagó el usuario en Ajustes: se respeta
 * hasta que él lo vuelva a encender. El estado ([state]: "1 <pid>") sobrevive al reinicio del daemon tras reinstalar.
 */
class A11yKeeper(private val shell: Shell, private val state: File) {
    /** Una vuelta del sondeo; devuelve qué hizo (para el log) o null si nada. */
    fun tick(): String? {
        val raw = shell.run("settings", "get", "secure", "enabled_accessibility_services").out.trim()
        val services = if (raw == "null") emptyList() else raw.split(':').filter { it.isNotBlank() }
        val pid = shell.run("pidof", PKG).out.trim().substringBefore(' ').toIntOrNull() ?: 0
        val (wanted, lastPid) = load()
        if (COMPONENT in services) {
            if (!wanted || lastPid != pid) save(true, pid)
            return null
        }
        if (!wanted) return null
        if (pid != 0 && pid == lastPid) {
            save(false, 0)
            return "accesibilidad apagada por el usuario (Inspector vivo): no se re-enciende"
        }
        shell.run("settings", "put", "secure", "enabled_accessibility_services", (services + COMPONENT).joinToString(":"))
        shell.run("settings", "put", "secure", "accessibility_enabled", "1")
        return "accesibilidad re-encendida (el Inspector se detuvo o se reinstaló)"
    }

    private fun load(): Pair<Boolean, Int> {
        val p = runCatching { state.readText().trim().split(' ') }.getOrNull() ?: return false to 0
        return (p.getOrNull(0) == "1") to (p.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    private fun save(wanted: Boolean, pid: Int) {
        runCatching { state.writeText(if (wanted) "1 $pid" else "0") }
    }

    companion object {
        const val PKG = "com.lordmacu.inspector"
        const val COMPONENT = "$PKG/$PKG.service.ForegroundWatcher"
    }
}
