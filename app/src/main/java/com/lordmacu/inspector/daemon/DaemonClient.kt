package com.lordmacu.inspector.daemon

import android.net.LocalSocket
import android.net.LocalSocketAddress

class DaemonClient {
    /** [timeoutMs]: tope de espera de la respuesta (soTimeout); un daemon colgado no cuelga al llamador. */
    private fun call(line: String, timeoutMs: Int = QUICK_TIMEOUT_MS): String {
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress("inspectord", LocalSocketAddress.Namespace.ABSTRACT))
            s.soTimeout = timeoutMs
            s.outputStream.write((line + "\n").toByteArray()); s.outputStream.flush()
            return s.inputStream.bufferedReader().readLine() ?: "err no-response"
        } finally { s.close() }
    }

    private fun parse(r: String): Result<String> =
        if (r.startsWith("ok")) Result.success(r.removePrefix("ok").trim()) else Result.failure(RuntimeException(r))

    fun launch(
        pkg: String, traceFromStart: Boolean, include: List<String> = emptyList(), exc: Int = AgentOptions.DEFAULT_EXC,
    ): Result<Int> = launchInfo(pkg, traceFromStart, include, exc).map { it.pid }

    /** Como [launch], con el aviso del daemon (archivo de arranque ignorado). */
    fun launchInfo(
        pkg: String, traceFromStart: Boolean, include: List<String> = emptyList(), exc: Int = AgentOptions.DEFAULT_EXC,
    ): Result<Launched> =
        runCatching { call(launchLine(pkg, traceFromStart, include, exc), LAUNCH_TIMEOUT_MS) }
            .fold({ parseLaunched(it) }, { Result.failure(it) })

    /** [cfgIgnored]: había un archivo de arranque y el daemon no lo usó (no era archivo regular o pasaba de 256 KiB). */
    data class Launched(val pid: Int, val cfgIgnored: Boolean)

    /** `ok <pids>` si inspectord responde. */
    fun status(): Result<String> = runCatching { call("status") }.fold({ parse(it) }, { Result.failure(it) })

    fun stop(pkg: String): Result<Unit> =
        runCatching { call("stop $pkg") }.fold({ parse(it).map { } }, { Result.failure(it) })

    companion object {
        /** `ok <pid> [cfg-ignored]` → pid (lo que sigue al pid son avisos del daemon). */
        fun parsePid(r: String): Result<Int> =
            if (r.startsWith("ok")) runCatching { r.removePrefix("ok").trim().substringBefore(' ').toInt() }
            else Result.failure(RuntimeException(r))

        /** `ok <pid> [cfg-ignored]` → pid y si el daemon ignoró el archivo de arranque. */
        fun parseLaunched(r: String): Result<Launched> = parsePid(r).map { Launched(it, r.split(' ').contains("cfg-ignored")) }

        /** `launch <pkg> 0|1 [exc=N] [prefijos...]`; `exc=` solo si no es el valor por defecto. */
        fun launchLine(pkg: String, trace: Boolean, include: List<String>, exc: Int): String =
            (listOf("launch", pkg, if (trace) "1" else "0") +
                (if (exc == AgentOptions.DEFAULT_EXC) emptyList() else listOf("exc=$exc")) + include).joinToString(" ")

        const val QUICK_TIMEOUT_MS = 3_000
        /** launch espera al agente hasta 90 s en el daemon (modo wrap arranca lento). */
        const val LAUNCH_TIMEOUT_MS = 100_000
    }
}
