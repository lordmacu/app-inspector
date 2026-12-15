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
        webviewDbg: Boolean = false, memCap: String = "", late: Boolean = false,
    ): Result<Int> = launchReply(pkg, traceFromStart, include, exc, cfg, procs, nativeTls, traceMain, webviewDbg, memCap, late)
        .mapCatching { parsePid(it).getOrThrow() }

    /** Como [launch] pero con la respuesta entera (`ok <pid>[ procs-ignored]`): el CLI la muestra para no tragarse el aviso. */
    fun launchReply(
        pkg: String, traceFromStart: Boolean, include: List<String> = emptyList(), exc: Int = AgentOptions.DEFAULT_EXC,
        cfg: String? = null, procs: List<String> = emptyList(), nativeTls: Boolean = false, traceMain: Boolean = false,
        webviewDbg: Boolean = false, memCap: String = "", late: Boolean = false,
    ): Result<String> {
        val body = cfg?.toByteArray(Charsets.UTF_8)?.takeIf { it.isNotEmpty() }
        if (body != null && body.size > InspectorDaemon.MAX_CFG_BYTES)
            return Result.failure(RuntimeException("err cfg: el archivo de arranque pasa de ${InspectorDaemon.MAX_CFG_BYTES / 1024} KiB"))
        return runCatching { call(launchLine(pkg, traceFromStart, include, exc, body?.size, procs, nativeTls, traceMain, webviewDbg, memCap, late), LAUNCH_TIMEOUT_MS, body) }
            .fold({ r -> parsePid(r).map { r.trim() } }, { Result.failure(it) })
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

    /** `ok <json>` de [DataDirReader.sqliteQuery]; ruta y SQL viajan en hex. */
    fun sqlexec(pkg: String, db: String, query: String, max: Int): Result<String> =
        runCatching { call("sqlite $pkg $max ${DataDirReader.stringToHex(db)} ${DataDirReader.stringToHex(query)}", 15_000) }.fold({ parse(it) }, { Result.failure(it) })

    /** Procesos de la app (uid de la app, incluye forks). */
    fun pprocs(pkg: String): Result<List<ProcInfo>> =
        runCatching { call("pprocs $pkg", 10_000) }.fold({ r -> parse(r).mapCatching { parseProcs(it) } }, { Result.failure(it) })

    /** Módulos ELF del proceso [pid] (según su maps). */
    fun pmaps(pkg: String, pid: Int): Result<List<com.lordmacu.inspector.wire.NativeModule>> =
        runCatching { call("pmaps $pkg $pid", 10_000) }.fold({ r -> parse(r).mapCatching { parseMaps(it) } }, { Result.failure(it) })

    /** Regiones de memoria del proceso [pid]; [from]/[to] = 0 sin límite. */
    fun pregions(pkg: String, pid: Int, from: Long, to: Long, onlyW: Boolean): Result<RegionsPage> =
        runCatching { call("pregions $pkg $pid ${java.lang.Long.toHexString(from)} ${java.lang.Long.toHexString(to)} ${if (onlyW) 1 else 0}", 10_000) }
            .fold({ r -> parse(r).mapCatching { parseRegions(it) } }, { Result.failure(it) })

    /** Exactamente [len] bytes de [addr] en el proceso [pid]. */
    fun pread(pkg: String, pid: Int, addr: Long, len: Int): Result<ByteArray> =
        runCatching { call("pread $pkg $pid ${java.lang.Long.toHexString(addr)} $len", 10_000) }.fold({ r -> parse(r).mapCatching { parseRead(it, len) } }, { Result.failure(it) })

    /** [from]/[to]/[after] = 0 sin límite; [module] = nombre de módulo o null. */
    fun pfind(pkg: String, pid: Int, pattern: ByteArray, max: Int, from: Long, to: Long, after: Long, module: String? = null)
        : Result<com.lordmacu.inspector.wire.AgentMessage.NativeHits> {
        val line = "pfind $pkg $pid ${hexOf(pattern)} $max ${java.lang.Long.toHexString(from)} ${java.lang.Long.toHexString(to)} ${java.lang.Long.toHexString(after)}" +
            (module?.let { " " + hexOf(it.toByteArray(Charsets.UTF_8)) } ?: "")
        return runCatching { call(line, 30_000) }.fold({ r -> parse(r).mapCatching { parseFind(it) } }, { Result.failure(it) })
    }

    /** HW breakpoint (x|w|rw) en [addr] de todos los hilos de [pid]; espera hasta [timeoutMs] + margen. [derefSpec] = `reg:off:len,…` (null = sin deref). */
    fun phwbp(pkg: String, pid: Int, addr: Long, type: String, count: Int, timeoutMs: Int, len: Int, derefSpec: String? = null, ret: Boolean = false, stack: Int = 0): Result<HwbpResult> =
        runCatching { call("phwbp ${hwbpArgs(pkg, pid, addr, type, count, timeoutMs, len, derefSpec, ret)} $stack", timeoutMs + 5_000) }
            .fold({ r -> parse(r).mapCatching { parseHwbp(decodeLines(it)) } }, { Result.failure(it) })

    /** Igual que [phwbp] pero desatendido: devuelve el token para [phwbpPoll]/[phwbpStop]. [stop] = SIGSTOP al proceso en el primer hit (freeze-on-hit). */
    fun phwbpWatch(pkg: String, pid: Int, addr: Long, type: String, count: Int, timeoutMs: Int, len: Int, derefSpec: String? = null, ret: Boolean = false, follow: Boolean = false, stop: Boolean = false, filterSpec: String? = null, chainSpec: String? = null, stack: Int = 0): Result<String> =
        runCatching { call("phwbp-watch ${hwbpArgs(pkg, pid, addr, type, count, timeoutMs, len, derefSpec, ret)} ${if (follow) "1" else "0"} ${if (stop) "1" else "0"}${watchTail(filterSpec, chainSpec)} $stack", 15_000) }
            .fold({ r -> parse(r).mapCatching { parseToken(it) } }, { Result.failure(it) })

    fun phwbpPoll(pkg: String, token: String): Result<Triple<Boolean, List<HwbpSample>, Boolean>> =
        runCatching { call("phwbp-poll $pkg $token", 15_000) }.fold({ r -> parse(r).mapCatching { parsePoll(it) } }, { Result.failure(it) })

    fun phwbpStop(pkg: String, token: String): Result<Unit> =
        runCatching { call("phwbp-stop $pkg $token", 15_000) }.fold({ parse(it).map { } }, { Result.failure(it) })

    /** Reanuda (SIGCONT) un proceso [pid] congelado por un phwbpWatch con stop=true. */
    fun phwbpResume(pkg: String, pid: Int): Result<Unit> =
        runCatching { call("phwbp-resume $pkg $pid", 15_000) }.fold({ parse(it).map { } }, { Result.failure(it) })

    /** Captura de red; devuelve (ruta en el device, paquetes). [host] = IP "a.b.c.d" o null. */
    fun pcap(pkg: String, iface: String, port: Int, host: String?, seconds: Int, maxPkts: Int): Result<Pair<String, Int>> =
        runCatching { call("pcap $pkg $iface $port ${host?.let { hexOf(it.toByteArray(Charsets.UTF_8)) } ?: "-"} $seconds $maxPkts", seconds * 1000 + 10_000) }
            .fold({ r -> parse(r).mapCatching { parsePcap(it) } }, { Result.failure(it) })

    /** Vuelca una región [addr,len) del pid a un archivo en el device; devuelve (ruta, bytes escritos). */
    fun pdump(pkg: String, pid: Int, addr: Long, len: Long): Result<Pair<String, Long>> =
        runCatching { call("pdump $pkg $pid ${java.lang.Long.toHexString(addr)} ${java.lang.Long.toHexString(len)}", 180_000) }
            .fold({ r -> parse(r).mapCatching { parsePdump(it) } }, { Result.failure(it) })

    private fun hwbpArgs(pkg: String, pid: Int, addr: Long, type: String, count: Int, timeoutMs: Int, len: Int, derefSpec: String?, ret: Boolean) =
        "$pkg $pid ${java.lang.Long.toHexString(addr)} $type $count $timeoutMs $len ${derefSpec?.let { hexOf(it.toByteArray(Charsets.UTF_8)) } ?: "-"} ${if (ret) 1 else 0}"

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
        /** Cuerpo de `agents` (`<pid>:<proceso>,…`, ya sin `ok`) → pares (pid, proceso); ignora lo que no encaje. */
        fun parseAgents(body: String): List<Pair<Int, String>> =
            body.split(',').mapNotNull { t -> t.substringBefore(':').toIntOrNull()?.let { it to t.substringAfter(':', "") }?.takeIf { it.second.isNotEmpty() } }

        /** `ok <pid> […]` → pid (lo que siguiera al pid serían avisos del daemon). */
        fun parsePid(r: String): Result<Int> =
            if (r.startsWith("ok")) runCatching { r.removePrefix("ok").trim().substringBefore(' ').toInt() }
            else Result.failure(RuntimeException(r))

        /** `launch <pkg> 0|1 [exc=N] [main=1] [procs=a,b] [nativetls=1] [webviewdbg=1] [memcap=<módulo>] [late=1] [cfg=<bytes>] [prefijos...]`; `exc=` solo si no es el valor por defecto. `late=1` va tras `memcap=` y antes de `cfg=` (ver handle/cfgLength). */
        fun launchLine(pkg: String, trace: Boolean, include: List<String>, exc: Int, cfgBytes: Int? = null, procs: List<String> = emptyList(), nativeTls: Boolean = false, traceMain: Boolean = false, webviewDbg: Boolean = false, memCap: String = "", late: Boolean = false): String =
            (listOf("launch", pkg, if (trace) "1" else "0") +
                (if (exc == AgentOptions.DEFAULT_EXC) emptyList() else listOf("exc=$exc")) +
                (if (traceMain) listOf("main=1") else emptyList()) +
                (if (procs.isEmpty()) emptyList() else listOf("procs=" + procs.joinToString(","))) +
                (if (nativeTls) listOf("nativetls=1") else emptyList()) +
                (if (webviewDbg) listOf("webviewdbg=1") else emptyList()) +
                (if (memCap.isEmpty()) emptyList() else listOf("memcap=$memCap")) +
                (if (late) listOf("late=1") else emptyList()) +
                (if (cfgBytes == null) emptyList() else listOf("cfg=$cfgBytes")) + include).joinToString(" ")

        class ProcInfo(val pid: Int, val ppid: Int, val name: String)
        data class Region(val base: Long, val size: Long, val perms: String, val label: String)
        data class RegionsPage(val regions: List<Region>, val truncated: Boolean, val nextFrom: Long)

        private fun bad(what: String): Nothing = throw RuntimeException("respuesta inválida del daemon ($what)")
        /** Cola del comando phwbp-watch: " <filterHex|-> <chainHex|->" (hex UTF-8 de los specs). */
        internal fun watchTail(filterSpec: String?, chainSpec: String?) =
            " ${filterSpec?.let { hexOf(it.toByteArray(Charsets.UTF_8)) } ?: "-"} ${chainSpec?.let { hexOf(it.toByteArray(Charsets.UTF_8)) } ?: "-"}"

        private fun hexOf(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun unhex(h: String): ByteArray {
            if (h.length % 2 != 0 || h.any { Character.digit(it, 16) < 0 }) bad("hex")
            return ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        private fun hexAddr(h: String): Long = (if (h.isEmpty() || h.length > 16) null else h.toULongOrNull(16)?.toLong()) ?: bad("dirección")
        private fun int(s: String): Int = s.toIntOrNull()?.takeIf { it >= 0 } ?: bad("entero")
        private fun long(s: String): Long = s.toLongOrNull()?.takeIf { it >= 0 } ?: bad("entero")
        private fun items(body: String) = if (body == "-" || body.isEmpty()) emptyList() else body.split(',')

        /** `<pid>:<ppid>:<nombreHex>,…` (`-` = vacío). */
        fun parseProcs(body: String): List<ProcInfo> = items(body).map { e ->
            val f = e.split(':'); if (f.size != 3) bad("pprocs")
            ProcInfo(int(f[0]), int(f[1]), String(unhex(f[2]), Charsets.UTF_8))
        }

        /** `<baseHex>:<sizeDec>:<pathHex>,…`; name = basename del path. */
        fun parseMaps(body: String): List<com.lordmacu.inspector.wire.NativeModule> = items(body).map { e ->
            val f = e.split(':'); if (f.size != 3) bad("pmaps")
            val path = String(unhex(f[2]), Charsets.UTF_8)
            com.lordmacu.inspector.wire.NativeModule(path.substringAfterLast('/'), path, hexAddr(f[0]), long(f[1]))
        }

        /** `<trunc 0|1> <nextFromHex> <baseHex>:<sizeDec>:<permsHex>:<labelHex>,…` (`-` = vacío). */
        fun parseRegions(body: String): RegionsPage {
            val f = body.split(' '); if (f.size != 3) bad("pregions")
            val trunc = when (f[0]) { "0" -> false; "1" -> true; else -> bad("trunc") }
            val regions = items(f[2]).map { e ->
                val r = e.split(':'); if (r.size != 4) bad("region")
                Region(hexAddr(r[0]), long(r[1]), String(unhex(r[2]), Charsets.UTF_8), String(unhex(r[3]), Charsets.UTF_8))
            }
            return RegionsPage(regions, trunc, hexAddr(f[1]))
        }

        /** base64 de exactamente [len] bytes. */
        fun parseRead(body: String, len: Int): ByteArray {
            val d = try { java.util.Base64.getDecoder().decode(body) } catch (_: IllegalArgumentException) { bad("base64") }
            if (d.size != len) bad("longitud")
            return d
        }

        /** `<trunc 0|1> <scannedDec> <resumeHex> <hits>`; hit = `<addrHex>:<patOffDec>:<ctxHex>`. */
        fun parseFind(body: String): com.lordmacu.inspector.wire.AgentMessage.NativeHits {
            val f = body.split(' '); if (f.size != 4) bad("pfind")
            val trunc = when (f[0]) { "0" -> false; "1" -> true; else -> bad("trunc") }
            val hits = items(f[3]).map { e ->
                val h = e.split(':'); if (h.size != 3) bad("hit")
                com.lordmacu.inspector.wire.NativeHit(hexAddr(h[0]), int(h[1]), unhex(h[2]))
            }
            return com.lordmacu.inspector.wire.AgentMessage.NativeHits(0, trunc, long(f[1]), hits, hexAddr(f[2]))
        }

        class DerefHit(val at: Long, val hex: String)
        class HwbpSample(val tid: Int, val pc: Long, val sp: Long, val x: List<Long>, val ret: Boolean = false, val deref: List<DerefHit> = emptyList(), val stack: List<Long> = emptyList())
        class HwbpResult(val opened: Int, val of: Int, val errno: Int, val samples: List<HwbpSample>, val hits: Int, val timedout: Boolean, val alive: Boolean, val retBankFull: Boolean = false)

        private fun hwbpHx(s: String): Long = s.removePrefix("0x").let { if (it.isEmpty() || it.length > 16) bad("hwbp") else it.toULongOrNull(16)?.toLong() ?: bad("hwbp") }

        private fun parseSample(o: org.json.JSONObject): HwbpSample {
            val xs = o.getJSONArray("x"); val ds = o.optJSONArray("deref"); val st = o.optJSONArray("stack")
            return HwbpSample(o.getInt("tid"), hwbpHx(o.getString("pc")), hwbpHx(o.getString("sp")), List(xs.length()) { hwbpHx(xs.getString(it)) },
                o.optBoolean("ret", false), if (ds == null) emptyList() else List(ds.length()) { ds.getJSONObject(it).let { d -> DerefHit(hwbpHx(d.getString("at")), d.getString("hex")) } },
                if (st == null) emptyList() else List(st.length()) { hwbpHx(st.getString(it)) })
        }

        /** `ok <token>` → token (`<childpid>:hwbp-<ts>.ndjson`). */
        fun parseToken(body: String): String = body.trim().takeIf { InspectorDaemon.HWBP_TOKEN.matches(it) } ?: bad("token")

        /** `<done 0|1> <base64(NDJSON)>` → (done, samples); las líneas opened/done no son samples y una última línea a medio escribir se ignora. */
        fun parsePoll(body: String): Triple<Boolean, List<HwbpSample>, Boolean> {
            val f = body.split(' ', limit = 2); if (f.size != 2) bad("poll")
            val done = when (f[0]) { "0" -> false; "1" -> true; else -> bad("poll") }
            val lines = decodeLines(f[1])
            var retBankFull = false
            val samples = try {
                lines.mapIndexedNotNull { i, l ->
                    val o = try { org.json.JSONObject(l) } catch (e: org.json.JSONException) { if (i == lines.lastIndex) null else throw e }
                    when {
                        o == null -> null
                        o.has("tid") -> parseSample(o)
                        else -> { if (o.optBoolean("retBankFull", false)) retBankFull = true; null }  // la línea final `done` trae el aviso (como en phwbp síncrono)
                    }
                }
            } catch (e: org.json.JSONException) { bad("poll") }
            return Triple(done, samples, retBankFull)
        }

        /** `<rutaDevice> <paquetes>`. */
        fun parsePcap(body: String): Pair<String, Int> {
            val f = body.trim().split(' '); if (f.size != 2 || !f[0].startsWith("/")) bad("pcap")
            return f[0] to int(f[1])
        }

        /** `<rutaDevice> <bytes>`. */
        fun parsePdump(body: String): Pair<String, Long> {
            val f = body.trim().split(' '); if (f.size != 2 || !f[0].startsWith("/")) bad("pdump")
            return f[0] to (f[1].toLongOrNull() ?: bad("pdump"))
        }

        private fun decodeLines(b64: String): List<String> {
            val d = try { java.util.Base64.getDecoder().decode(b64) } catch (_: IllegalArgumentException) { bad("base64") }
            return String(d, Charsets.UTF_8).lines().filter { it.isNotBlank() }
        }

        /** Salida del helper: 1ª línea `{opened,of,errno}`, samples `{tid,pc,sp,x[]}`, última `{done,hits,timedout,alive}` (hex como "0x.."). */
        fun parseHwbp(lines: List<String>): HwbpResult {
            if (lines.size < 2) bad("hwbp")
            try {
                val head = org.json.JSONObject(lines.first()); val tail = org.json.JSONObject(lines.last())
                if (!head.has("opened") || !tail.optBoolean("done", false)) bad("hwbp")
                val samples = lines.subList(1, lines.size - 1).map { parseSample(org.json.JSONObject(it)) }
                return HwbpResult(head.getInt("opened"), head.getInt("of"), head.getInt("errno"), samples, tail.getInt("hits"), tail.getBoolean("timedout"), tail.getBoolean("alive"), tail.optBoolean("retBankFull", false))
            } catch (e: org.json.JSONException) { bad("hwbp") }
        }

        const val QUICK_TIMEOUT_MS = 3_000
        /** launch espera al agente hasta 90 s en el daemon (modo wrap arranca lento). */
        const val LAUNCH_TIMEOUT_MS = 100_000
    }
}
