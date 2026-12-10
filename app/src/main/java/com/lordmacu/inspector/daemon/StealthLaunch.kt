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
     * Adjuntar en bindApplication (`am start --attach-agent-bind`, API 28+) solo con `ro.debuggable=1`. Sin él, AMS rechaza el agente de
     * una app no depurable de una forma que no se puede atrapar (API 29-32: excepción en un hilo de system_server, que se reinicia;
     * API 33+: lo ignora y la app arranca sin agente): ahí se usa el attach tardío, con su propio toggle de ro.debuggable.
     */
    fun bindAttach(shell: Shell): Boolean =
        (shell.run("getprop", "ro.build.version.sdk").out.trim().toIntOrNull() ?: 0) >= 28 && shell.run("getprop", "ro.debuggable").out.trim() == "1"

    /** `am` rechaza con una línea que EMPIEZA por `Error`/`Exception` (o un `java.…Exception`); el eco del componente ("cmp=…ErrorActivity") no cuenta. */
    fun amRefused(out: String): Boolean = out.lineSequence().any { l -> l.trimStart().let { it.startsWith("Error") || it.startsWith("Exception") || it.startsWith("java.") } }

    /**
     * true si la app resuelve a un ABI de 32 bits (`primaryCpuAbi` de `dumpsys package`): no hay agente para ella.
     * `primaryCpuAbi=null` (app sin libs nativas) → false: se acepta y `agentPath` usa el arm64 del dispositivo.
     */
    fun is32BitApp(shell: Shell, pkg: String): Boolean {
        val abi = PRIMARY_ABI.find(shell.run("dumpsys", "package", pkg).out)?.groupValues?.get(1)
        return abi != null && abi in ABI_32
    }

    /** ABI → subcarpeta de instrucción dentro de `.../lib` (la carpeta NO se llama como el ABI: `arm64-v8a`→`arm64`). */
    private val ABI_TO_ISA = mapOf(
        "arm64-v8a" to "arm64", "x86_64" to "x86_64",
        "armeabi-v7a" to "arm", "armeabi" to "arm", "x86" to "x86",
    )

    private val NATIVE_LIB_DIR = Regex("nativeLibraryDir=(\\S+)")
    private val LEGACY_LIB_DIR = Regex("legacyNativeLibraryDir=(\\S+)")

    /**
     * Carpeta de libs nativas de la app objetivo (fallback sin módulo): etiqueta `apk_data_file`, transitable y
     * ejecutable por la propia app (de ahí carga sus `.so`). Se saca de `dumpsys package <pkg>`: `nativeLibraryDir=`
     * directo si aparece, si no `<legacyNativeLibraryDir>/<isa>` (la subcarpeta es la instrucción —arm64—, no el ABI
     * —arm64-v8a—; apps de 32 bits ya se rechazaron con `err abi`). null si no se resuelve o la carpeta no existe
     * (`err nativelib-dir`). Se valida ruta absoluta bajo /data/app o `.../lib`.
     */
    fun nativeLibDir(shell: Shell, pkg: String): String? {
        val out = shell.run("dumpsys", "package", pkg).out
        val dir = NATIVE_LIB_DIR.find(out)?.groupValues?.get(1) ?: run {
            val legacy = LEGACY_LIB_DIR.find(out)?.groupValues?.get(1) ?: return null
            val isa = ABI_TO_ISA[PRIMARY_ABI.find(out)?.groupValues?.get(1)] ?: return null
            "$legacy/$isa"
        }
        if (!dir.startsWith("/data/app/") && !(dir.startsWith("/data/") && dir.contains("/lib"))) return null
        if (shell.run("ls", "-d", dir).code != 0) return null
        return dir
    }

    /** Contexto SELinux de un `.so` hermano en [dir] (lo lee `ls -Z`); si no hay, `u:object_r:apk_data_file:s0`. */
    fun siblingSoContext(shell: Shell, dir: String): String =
        shell.run("ls", "-Z", dir).out.lines().map { it.trim() }
            .firstOrNull { it.endsWith(".so") }
            ?.split(Regex("\\s+"))?.firstOrNull { it.startsWith("u:") }
            ?: "u:object_r:apk_data_file:s0"

    /** Marcadores de packers/anti-tamper conocidos (subcadena, case-insensitive) en los nombres de libs de la app. */
    private val PACKER_MARKERS = listOf(
        "libdexhelper", "libranger", "libprotection", "libjiagu",
        "libsecshell", "libshella", "libnesec", "libbangcle",
    )

    /** true si alguna lib de la app casa un marcador de packer: esas apps van por el camino tardío (attach al vivo, sin relanzar). */
    fun isAntiTamperApp(libNames: List<String>): Boolean {
        val lower = libNames.map { it.lowercase() }
        return PACKER_MARKERS.any { m -> lower.any { it.contains(m) } }
    }

    /** `u0 <pkg>/<actividad>` en una salida de `dumpsys activity activities`/`window`. */
    private val FOCUS_PKG = Regex("u0 ([\\w.]+)/")

    /** Línea de la actividad RESUMIDA (`mResumedActivity`/`topResumedActivity`), hasta el fin de línea. */
    private val RESUMED_LINE = Regex("(?i)ResumedActivity.*")

    /**
     * Paquete de la actividad resumida/enfocada en esa salida de dumpsys (token `u0 <pkg>/`); null si no hay.
     * Prefiere la línea de la actividad RESUMIDA (inequívoca en volcados multi-sección, donde el primer `u0/` puede
     * ser una app pausada / en el back stack); si el formato no la trae, cae al primer `u0 <pkg>/` del volcado.
     */
    fun focusedPackage(dumpsysOut: String): String? {
        val line = RESUMED_LINE.find(dumpsysOut)?.value
            ?: return FOCUS_PKG.find(dumpsysOut)?.groupValues?.get(1)  // sin línea resumida: formato viejo
        return FOCUS_PKG.find(line)?.groupValues?.get(1)  // línea sin paquete (`mResumedActivity: null`) => nadie resumido
    }
}
