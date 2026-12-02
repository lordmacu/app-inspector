package com.lordmacu.inspector.daemon

/**
 * Selección de estrategia de lanzamiento (fase 8, Task 8). El daemon corre on-device y no ve la serie de adb:
 * distingue emulador de teléfono real por las props del sistema. El emulador mantiene el camino `wrap` de siempre;
 * el teléfono real usa la inyección sigilosa de [InspectorDaemon.stealthLaunch].
 */
object StealthLaunch {
    /** ABIs de 32 bits: el agente solo se compila para arm64/x86_64 (`agentPath` no tiene dónde buscarlo si no). */
    private val ABI_32 = setOf("armeabi", "armeabi-v7a", "x86", "mips")

    private val PRIMARY_ABI = Regex("primaryCpuAbi=(\\S+)")

    /** Emulador si `ro.boot.qemu`/`ro.kernel.qemu` = 1 o el hardware es ranchu/goldfish; si no, teléfono real. */
    fun isEmulator(shell: Shell): Boolean {
        if (shell.run("getprop", "ro.boot.qemu").out.trim() == "1") return true
        if (shell.run("getprop", "ro.kernel.qemu").out.trim() == "1") return true
        val hw = shell.run("getprop", "ro.hardware").out.trim()
        return hw.contains("ranchu") || hw.contains("goldfish")
    }

    /**
     * true si la app resuelve a un ABI de 32 bits (`primaryCpuAbi` de `dumpsys package`): no hay agente para ella.
     * `primaryCpuAbi=null` (app sin libs nativas) → false: se acepta y `agentPath` usa el arm64 del dispositivo.
     */
    fun is32BitApp(shell: Shell, pkg: String): Boolean {
        val abi = PRIMARY_ABI.find(shell.run("dumpsys", "package", pkg).out)?.groupValues?.get(1)
        return abi != null && abi in ABI_32
    }
}
