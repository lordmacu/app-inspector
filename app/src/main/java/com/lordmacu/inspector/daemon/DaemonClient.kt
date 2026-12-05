package com.lordmacu.inspector.daemon

import android.net.LocalSocket
import android.net.LocalSocketAddress

class DaemonClient {
    /** [timeoutMs]: tope de espera de la respuesta (soTimeout); un daemon colgado no cuelga al llamador. */
    private fun call(line: String, timeoutMs: Int = QUICK_TIMEOUT_MS, body: ByteArray? = null): String {
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress("inspectord", LocalSocketAddress.Namespace.ABSTRACT))
            // Los nombres abstractos no tienen dueño: inspectord corre como root; otro uid es un impostor.
            if (s.peerCredentials.uid != 0) throw java.io.IOException("inspectord impostor")
            s.soTimeout = timeoutMs
            // Un daemon que rechaza antes de leer el cuerpo (err bad-cfg, err ocupado, daemon viejo) cierra su lado: la
            // escritura puede dar EPIPE, pero su respuesta ya está en el socket y se lee igual.
            try { s.outputStream.write((line + "\n").toByteArray()); body?.let { s.outputStream.write(it) }; s.outputStream.flush() }
            catch (_: java.io.IOException) { }
            return s.inputStream.bufferedReader().readLine() ?: "err no-response"
        } finally { s.close() }
    }

    private fun parse(r: String): Result<String> =
        if (r.startsWith("ok")) Result.success(r.removePrefix("ok").trim()) else Result.failure(RuntimeException(r))

    /**
     * [cfg]: archivo de arranque (`hook …`/`inc …`/`exc …`, ya traducidos) que viaja en el mismo pedido; el daemon lo
     * entrega al agente con `cfg=` y lo borra al terminar. Vacío = sin archivo; más de 256 KiB = error.
     */
    fun launch(
        pkg: String, traceFromStart: Boolean, include: List<String> = emptyList(), exc: Int = AgentOptions.DEFAULT_EXC,
        cfg: String? = null, procs: List<String> = emptyList(), nativeTls: Boolean = false, traceMain: Boolean = false,
        webviewDbg: Boolean = false, memCap: String = "",
    ): Result<Int> {
        val body = cfg?.toByteArray(Charsets.UTF_8)?.takeIf { it.isNotEmpty() }
        if (body != null && body.size > InspectorDaemon.MAX_CFG_BYTES)
            return Result.failure(RuntimeException("err cfg: el archivo de arranque pasa de ${InspectorDaemon.MAX_CFG_BYTES / 1024} KiB"))
        return runCatching { call(launchLine(pkg, traceFromStart, include, exc, body?.size, procs, nativeTls, traceMain, webviewDbg, memCap), LAUNCH_TIMEOUT_MS, body) }
            .fold({ parsePid(it) }, { Result.failure(it) })
    }

    /** `ok <pids>` si inspectord responde. */
    fun status(): Result<String> = runCatching { call("status") }.fold({ parse(it) }, { Result.failure(it) })

    /** `ok <pid>:<proceso>,…` */
    fun agents(pkg: String): Result<String> = runCatching { call("agents $pkg") }.fold({ parse(it) }, { Result.failure(it) })

    /** `perf on`: baja perf_event_paranoid (lo pide un gancho nativo --hw); `perf off` lo restaura. */
    fun perf(on: Boolean): Result<Unit> =
        runCatching { call(if (on) "perf on" else "perf off") }.fold({ parse(it).map { } }, { Result.failure(it) })

    /** `ok <json>` de [DataDirReader.prefs]. */
    fun prefs(pkg: String, name: String?): Result<String> =
        runCatching { call("prefs $pkg" + (name?.let { " $it" } ?: ""), 10_000) }.fold({ parse(it) }, { Result.failure(it) })

    /** `ok <total> <base64>`; la ruta viaja en hex. */
    fun fread(pkg: String, path: String, offset: Long, len: Int): Result<String> =
        runCatching { call("fread $pkg $offset $len ${DataDirReader.stringToHex(path)}", 10_000) }.fold({ parse(it) }, { Result.failure(it) })

    fun stop(pkg: String): Result<Unit> =
        runCatching { call("stop $pkg") }.fold({ parse(it).map { } }, { Result.failure(it) })

    companion object {
        /** shortcut: tras un native-hook --hw, perf queda bajo hasta reiniciar el Inspector o el daemon (sus ganchos no se cuentan); contarlos si molesta. */
        @Volatile var perfPinned = false
            private set
        private val perfLock = Any()

        /** native-hook --hw: baja perf y lo fija. Atómico con [perfOffUnlessPinned]: un `perf off` en vuelo no lo deshace. */
        fun pinPerf(): Result<Unit> = synchronized(perfLock) { DaemonClient().perf(true).onSuccess { perfPinned = true } }

        /** `perf off` de las vigilancias state --hw, salvo que un native-hook --hw lo haya fijado. */
        fun perfOffUnlessPinned(): Result<Unit> = synchronized(perfLock) { if (perfPinned) Result.success(Unit) else DaemonClient().perf(false) }
        /** `ok <pid> […]` → pid (lo que siguiera al pid serían avisos del daemon). */
        fun parsePid(r: String): Result<Int> =
            if (r.startsWith("ok")) runCatching { r.removePrefix("ok").trim().substringBefore(' ').toInt() }
            else Result.failure(RuntimeException(r))

        /** `launch <pkg> 0|1 [exc=N] [main=1] [procs=a,b] [nativetls=1] [webviewdbg=1] [memcap=<módulo>] [cfg=<bytes>] [prefijos...]`; `exc=` solo si no es el valor por defecto. */
        fun launchLine(pkg: String, trace: Boolean, include: List<String>, exc: Int, cfgBytes: Int? = null, procs: List<String> = emptyList(), nativeTls: Boolean = false, traceMain: Boolean = false, webviewDbg: Boolean = false, memCap: String = ""): String =
            (listOf("launch", pkg, if (trace) "1" else "0") +
                (if (exc == AgentOptions.DEFAULT_EXC) emptyList() else listOf("exc=$exc")) +
                (if (traceMain) listOf("main=1") else emptyList()) +
                (if (procs.isEmpty()) emptyList() else listOf("procs=" + procs.joinToString(","))) +
                (if (nativeTls) listOf("nativetls=1") else emptyList()) +
                (if (webviewDbg) listOf("webviewdbg=1") else emptyList()) +
                (if (memCap.isEmpty()) emptyList() else listOf("memcap=$memCap")) +
                (if (cfgBytes == null) emptyList() else listOf("cfg=$cfgBytes")) + include).joinToString(" ")

        const val QUICK_TIMEOUT_MS = 3_000
        /** launch espera al agente hasta 90 s en el daemon (modo wrap arranca lento). */
        const val LAUNCH_TIMEOUT_MS = 100_000
    }
}
