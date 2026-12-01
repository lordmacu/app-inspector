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

    fun launch(pkg: String, traceFromStart: Boolean, include: List<String> = emptyList()): Result<Int> =
        runCatching { call((listOf("launch", pkg, if (traceFromStart) "1" else "0") + include).joinToString(" "), LAUNCH_TIMEOUT_MS) }
            .fold({ parse(it).mapCatching { v -> v.toInt() } }, { Result.failure(it) })

    /** `ok <pids>` si inspectord responde. */
    fun status(): Result<String> = runCatching { call("status") }.fold({ parse(it) }, { Result.failure(it) })

    fun stop(pkg: String): Result<Unit> =
        runCatching { call("stop $pkg") }.fold({ parse(it).map { } }, { Result.failure(it) })

    companion object {
        const val QUICK_TIMEOUT_MS = 3_000
        /** launch espera al agente hasta 90 s en el daemon (modo wrap arranca lento). */
        const val LAUNCH_TIMEOUT_MS = 100_000
    }
}
