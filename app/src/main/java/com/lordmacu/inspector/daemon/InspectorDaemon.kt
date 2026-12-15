package com.lordmacu.inspector.daemon

import android.net.LocalServerSocket
import java.io.File
import kotlin.concurrent.thread
import kotlin.system.exitProcess

class InspectorDaemon(
    private val shell: Shell,
    private val registry: WrapRegistry,
    private val allowlist: () -> Set<String>,
    private val inspectorUid: Int,
    private val agentWaitMs: Long = 90_000,
    /** Ventana para que aparezca el pid de un proceso hijo (`procs=` en físico): puede spawnear mucho después del principal (p. ej. al dar Play). */
    private val childWaitMs: Long = 180_000,
    private val scriptDir: String = SCRIPT_DIR,
    private val writeFile: (path: String, text: String) -> Unit = ::writeNew,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },  // monótono: el TTL no depende del reloj de pared
    private val secondaryTtlMs: Long = 600_000,
    /** `libinspector.so` extraído de la copia verificada del APK (root-only); null = el del APK instalado (tests/emulador sin módulo). */
    private val verifiedAgent: String? = null,
    /** Cómo correr el watcher de cada proceso hijo (`procs=` en físico): hilo real en producción, inline en tests (determinista). */
    private val runAsync: (() -> Unit) -> Unit = { thread(isDaemon = true) { it() } },
    /** Intervalo de sondeo del pid del hijo (inyectable para no dormir en tests). */
    private val childPollMs: Long = 500,
    /** perf_event_paranoid del kernel (null = el archivo no existe); inyectables para probar sin /proc. */
    private val readPerf: () -> String? = { runCatching { File(PERF_FILE).readText().trim() }.getOrNull() },
    private val writePerf: (String) -> Boolean = { v -> runCatching { File(PERF_FILE).writeText(v) }.isSuccess },
    /** Raíz de los data dirs (inyectable en tests). */
    private val dataRoot: String = "/data/data",
    /** Memoria de otros procesos de la app vía /proc y uid de la app (stat del data dir); inyectables en tests. */
    private val procMem: ProcMem = ProcMem(RealProcFs),
    private val appUid: (File) -> Int? = { runCatching { android.system.Os.stat(it.path).st_uid }.getOrNull() },
    /** HW breakpoint por pid (helper nativo): devuelve el stdout del helper (JSON por líneas). El líder cablea el real. */
    private val hwbpExec: (pid: Int, addr: Long, type: String, count: Int, timeoutMs: Int, len: Int, derefHex: String, ret: Boolean, stackDepth: Int) -> String = { _, _, _, _, _, _, _, _, _ -> error("hwbp helper no cableado") },
    /** hwbp persistente: lanza el helper en modo desatendido y devuelve el token `<childpid>:hwbp-<ts>.ndjson`; poll devuelve el archivo crudo; stop mata y borra. El líder los cablea. */
    private val hwbpWatchExec: (pid: Int, addr: Long, type: String, count: Int, timeoutMs: Int, len: Int, derefHex: String, ret: Boolean, follow: Boolean, stop: Boolean, filterHex: String, chainHex: String, stackDepth: Int) -> String = { _, _, _, _, _, _, _, _, _, _, _, _, _ -> error("hwbp helper no cableado") },
    private val hwbpPollExec: (token: String) -> String = { error("hwbp helper no cableado") },
    private val hwbpStopExec: (token: String) -> Unit = { error("hwbp helper no cableado") },
    private val hwbpResumeExec: (pid: Int) -> Unit = { error("hwbp helper no cableado") },
    /** Captura de red: devuelve "<rutaDevice> <paquetes>". */
    private val pcapExec: (iface: String, port: Int, hostHex: String, seconds: Int, maxPkts: Int) -> String = { _, _, _, _, _ -> error("pcap no cableado") },
    /** Volcado de región a archivo world-readable en SCRIPT_DIR: devuelve "<rutaDevice> <bytes>". */
    private val pdumpExec: (pid: Int, uid: Int, addr: Long, len: Long) -> String = { _, _, _, _ -> error("pdump no cableado") },
    /** goLate: presupuesto para que la app asiente (foreground) antes del attach, y margen tras verla asentada; inyectables en tests. */
    private val settleWaitMs: Long = 25_000,
    private val settleMarginMs: Long = 1_500,
) {
    /** pkg -> generación: cada stealthLaunch/stop la incrementa; un watcher de generación vieja no adjunta. */
    private val generation = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private fun bumpGeneration(pkg: String): Int = generation.merge(pkg, 1, Int::plus)!!
    /** Serializa check `@inspector.<pid>` + attach de los hijos (dos watchers no adjuntan el mismo pid). Separado de [lock]: el attach espera hasta agentWaitMs. */
    private val childLock = Any()

    /** Procesos elegidos por paquete en el último `launch` (para `agents`; se pierde al reiniciar el daemon). */
    private val chosen = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    /** pids de cada secundario que ya tenían socket de agente al registrar su wrap (sobrevivientes de otro lanzamiento): sweep no los cuenta. */
    private val ignoredPids = java.util.concurrent.ConcurrentHashMap<String, Set<Int>>()
    /** token de hwbp-watch -> (pkg, pid del watcher): poll/stop exigen token propio (el pid podría reciclarse). */
    private val hwbpTokens = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()
    /** Serializa "registrar+setprop" de launch con "foto+limpieza" de sweep/stop. */
    private val lock = Any()

    /**
     * `relay <pid>`: puente entre la app Inspector y el socket `@inspector.<pid>` del agente. Con SELinux Enforcing la
     * constraint MLS `mlsconstrain unix_stream_socket connectto (l1 == l2 or t1/t2 == mlstrustedsubject)` impide que una
     * `untrusted_app` (el Inspector) conecte a otra de categorías distintas (la app objetivo), y una regla `allow` no la
     * salta. El daemon corre en el dominio `magisk` (mlstrustedsubject) y sí puede; el agente acepta uid 0. Responde
     * `ok <uid del agente>` (el cliente lo compara con el uid de la app) y copia bytes en ambos sentidos hasta que uno cierre.
     */
    fun relay(pid: Int, peerUid: Int, client: android.net.LocalSocket, relays: java.util.concurrent.Semaphore) {
        val out = client.outputStream
        fun reply(s: String) = runCatching { out.write("$s\n".toByteArray()); out.flush() }
        if (peerUid != inspectorUid && peerUid != 0) { reply("err denied"); return }
        if (!relays.tryAcquire()) { reply("err ocupado"); return }
        val agent = android.net.LocalSocket()
        try {
            try { agent.connect(android.net.LocalSocketAddress("inspector.$pid", android.net.LocalSocketAddress.Namespace.ABSTRACT)) }
            catch (e: java.io.IOException) { reply("err connect ${e.message ?: "?"}"); return }
            client.soTimeout = 0  // la sesión puede pasar mucho rato sin tráfico
            if (reply("ok ${agent.peerCredentials.uid}").isFailure) return
            val back = thread(isDaemon = true) { pump(agent.inputStream, out); runCatching { client.shutdownOutput() } }
            pump(client.inputStream, agent.outputStream)
            runCatching { agent.shutdownOutput() }; runCatching { agent.shutdownInput() }  // destraba el hilo de vuelta
            back.join(5_000)
        } finally { runCatching { agent.close() }; relays.release() }
    }

    /** [body]: contenido del archivo de arranque si la línea trae `cfg=<n>` (ver [readRequest]). */
    fun handle(line: String, peerUid: Int, body: ByteArray? = null): String {
        if (peerUid != inspectorUid && peerUid != 0) return "err denied"
        val a = line.trim().split(Regex("\\s+"))
        return try {
            when {
                a[0] == "launch" && a.size >= 3 && a[2] in listOf("0", "1") -> {
                    // Opcionales tras el trace, en este orden: exc=0|1|2 (modo de excepciones) y cfg=<n> (archivo de
                    // arranque: n bytes UTF-8 que siguen a la línea en el mismo socket).
                    var k = 3
                    val excTok = a.getOrNull(k)?.takeIf { it.startsWith("exc=") }?.also { k++ }
                    val exc = if (excTok == null) AgentOptions.DEFAULT_EXC else excTok.removePrefix("exc=").toIntOrNull() ?: -1
                    val traceMain = a.getOrNull(k) == "main=1"
                    if (traceMain) k++
                    val procsTok = a.getOrNull(k)?.takeIf { it.startsWith("procs=") }?.also { k++ }
                    val procs = procsTok?.removePrefix("procs=")?.split(',') ?: emptyList()  // un nombre vacío (procs= o a,,b) lo rechaza ProcPlan
                    val nativeTls = a.getOrNull(k) == "nativetls=1"
                    if (nativeTls) k++
                    val webviewDbg = a.getOrNull(k) == "webviewdbg=1"
                    if (webviewDbg) k++
                    val memCapTok = a.getOrNull(k)?.takeIf { it.startsWith("memcap=") }?.also { k++ }
                    val memCap = memCapTok?.removePrefix("memcap=") ?: ""
                    val late = a.getOrNull(k) == "late=1"   // tras memcap=, antes de cfg= (sincronizado con launchLine/cfgLength)
                    if (late) k++
                    val cfgTok = a.getOrNull(k)?.takeIf { it.startsWith("cfg=") }?.also { k++ }
                    val include = a.drop(k)
                    val cfg = cfgTok?.let { decodeCfg(it.removePrefix("cfg=").toIntOrNull(), body) }
                    when {
                        !AgentOptions.validExc(exc) -> "err bad-exc"
                        !AgentOptions.validMemCap(memCap) -> "err bad-memcap"
                        cfgTok != null && cfg == null -> "err bad-cfg"
                        !AgentOptions.validInclude(include) -> "err bad-include"
                        else -> launch(a[1], a[2] == "1", include, exc, cfg, procs, nativeTls, traceMain, webviewDbg, memCap, late)
                    }
                }
                a[0] == "stop" && a.size == 2 -> stop(a[1])
                a[0] == "perf" && a.size == 2 && a[1] == "on" -> perfOn()
                a[0] == "perf" && a.size == 2 && a[1] == "off" -> if (restorePerf()) "ok" else "err perf: no se pudo restaurar perf_event_paranoid"
                a[0] == "agents" && a.size == 2 -> agents(a[1])
                a[0] == "prefs" && a.size in 2..3 -> dataRead(a[1]) { dir -> "ok " + DataDirReader.prefs(dir, a[1], a.getOrNull(2)) }
                // fread <pkg> <offset> <len> <ruta en hex UTF-8> -> ok <total> <base64>
                a[0] == "fread" && a.size == 5 -> dataRead(a[1]) { dir ->
                    val off = a[2].toLongOrNull()?.takeIf { it >= 0 }; val len = a[3].toIntOrNull()?.takeIf { it in 0..DataDirReader.MAX_LEN }
                    val rel = DataDirReader.hexToString(a[4])
                    if (off == null || len == null || rel == null) "err bad-args"
                    else DataDirReader.readFile(dir, a[1], rel, off, len).let { "ok ${it.total} ${DataDirReader.encode(it.bytes, "base64")}" }
                }
                // sqlite <pkg> <max> <ruta hex> <sql hex> -> ok <json>: corre SQL read-only con el SQLite de Android, sin bajar la BD
                a[0] == "sqlite" && a.size == 5 -> dataRead(a[1]) { dir ->
                    val max = a[2].toIntOrNull()?.coerceIn(1, 1000) ?: 100
                    val rel = DataDirReader.hexToString(a[3]); val sql = DataDirReader.hexToString(a[4])
                    if (rel == null || sql == null) "err bad-args"
                    else try { "ok " + DataDirReader.sqliteQuery(dir, a[1], rel, sql, max, File(scriptDir)) }
                        catch (e: android.database.SQLException) { "err SQL: ${(e.message ?: "consulta inválida").replace('\n', ' ')}" }
                }
                a[0] == "pprocs" && a.size == 2 -> dataRead(a[1]) { dir -> withAppUid(dir) { procMem.pprocs(it) } }
                a[0] == "pmaps" && a.size == 3 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid -> ProcMem.parsePid(a[2])?.let { procMem.pmaps(it, uid) } ?: "err bad-args" }
                }
                // pregions <pkg> <pid> <fromHex> <toHex> <0|1 solo escribibles>
                a[0] == "pregions" && a.size == 6 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val pid = ProcMem.parsePid(a[2]); val from = ProcMem.parseAddr(a[3]); val to = ProcMem.parseAddr(a[4])
                        val w = when (a[5]) { "0" -> false; "1" -> true; else -> null }
                        if (pid == null || from == null || to == null || w == null) "err bad-args" else procMem.pregions(pid, uid, from, to, w)
                    }
                }
                a[0] == "pread" && a.size == 5 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val pid = ProcMem.parsePid(a[2]); val addr = ProcMem.parseAddr(a[3]); val len = a[4].toIntOrNull()
                        if (pid == null || addr == null || len == null || len !in 1..ProcMem.MAX_READ) "err bad-args" else procMem.pread(pid, uid, addr, len)
                    }
                }
                // phwbp <pkg> <pid> <addrHex> <x|w|rw> <count 1..64> <timeoutMs 1..30000> <len 1|2|4|8> <derefHex|-> <ret 0|1> -> ok <base64(stdout del helper)>
                a[0] == "phwbp" && (a.size == 10 || a.size == 11) -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val h = hwbpArgs(a, 30_000)
                        val stk = a.getOrNull(10)?.toIntOrNull()?.coerceIn(0, 64) ?: 0
                        if (h == null) "err bad-args"
                        else procMem.ownerError(h.pid, uid)
                            ?: "ok " + DataDirReader.encode(hwbpExec(h.pid, h.addr, a[4], h.count, h.tmo, h.len, a[8], h.ret, stk).toByteArray(), "base64")
                    }
                }
                // phwbp-watch <pkg> <pid> <addr> <type> <count> <timeoutMs 1..600000> <len> <derefHex|-> <ret> <follow 0|1> <stop 0|1> [<filterHex|-> <chainHex|->] -> ok <token>
                // filterHex/chainHex = hex(UTF-8) del spec de filtro / cadena de insp_hwbp ("-" o ausentes = sin filtro/cadena)
                a[0] == "phwbp-watch" && a.size in 12..15 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val h = hwbpArgs(a, 600_000)
                        val follow = when (a[10]) { "0" -> false; "1" -> true; else -> null }
                        val stop = when (a[11]) { "0" -> false; "1" -> true; else -> null }
                        val hasFc = a.size == 14 || a.size == 15  // filter+chain presentes (van juntos)
                        val filterHex = if (hasFc) a[12] else "-"
                        val chainHex = if (hasFc) a[13] else "-"
                        val stk = if (a.size == 13 || a.size == 15) a.last().toIntOrNull()?.coerceIn(0, 64) ?: 0 else 0
                        val hexOk = { s: String -> s == "-" || (s.length in 2..1024 && s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) }
                        if (h == null || follow == null || stop == null || !hexOk(filterHex) || !hexOk(chainHex)) "err bad-args"
                        else procMem.ownerError(h.pid, uid) ?: hwbpWatchExec(h.pid, h.addr, a[4], h.count, h.tmo, h.len, a[8], h.ret, follow, stop, filterHex, chainHex, stk).let { tok ->
                            tok.substringBefore(':').toIntOrNull()?.let { hwbpTokens[tok] = a[1] to it }  // poll/stop solo aceptan tokens que este pkg arrancó
                            "ok $tok"
                        }
                    }
                }
                // phwbp-poll <pkg> <token> -> ok <done 0|1> <base64(archivo)>
                a[0] == "phwbp-poll" && a.size == 3 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { _ ->
                        if (!HWBP_TOKEN.matches(a[2])) "err bad-args"
                        else if (hwbpTokens[a[2]]?.first != a[1]) "err unknown-token"  // de otra app, ya detenido, o inspectord se reinició
                        else hwbpPollExec(a[2]).let { c -> "ok " + (if (c.lineSequence().any { "\"done\":true" in it }) "1" else "0") + " " + DataDirReader.encode(c.toByteArray(), "base64") }
                    }
                }
                a[0] == "phwbp-stop" && a.size == 3 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { _ ->
                        if (!HWBP_TOKEN.matches(a[2])) "err bad-args"
                        else if (hwbpTokens[a[2]]?.first != a[1]) "err unknown-token"
                        else { hwbpTokens.remove(a[2]); hwbpStopExec(a[2]); "ok" }
                    }
                }
                // phwbp-resume <pkg> <pid> -> ok  (SIGCONT a un proceso congelado por freeze-on-hit)
                a[0] == "phwbp-resume" && a.size == 3 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val pid = a[2].toIntOrNull()
                        if (pid == null || pid < 1) "err bad-args"
                        else procMem.ownerError(pid, uid) ?: run { hwbpResumeExec(pid); "ok" }
                    }
                }
                // pdump <pkg> <pid> <addrHex> <lenHex 1..512MiB> -> ok <rutaDevice> <bytes>  (volcado best-effort para emulación offline)
                a[0] == "pdump" && a.size == 5 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val pid = ProcMem.parsePid(a[2]); val addr = ProcMem.parseAddr(a[3]); val len = ProcMem.parseAddr(a[4])
                        if (pid == null || addr == null || len == null || len < 1 || len > ProcMem.MAX_DUMP) "err bad-args"
                        else procMem.ownerError(pid, uid) ?: ("ok " + pdumpExec(pid, uid, addr, len))
                    }
                }
                // pcap <pkg> <iface|any> <port> <hostHex|-> <seconds 1..120> <maxPkts 1..4000> -> ok <rutaDevice> <paquetes>
                a[0] == "pcap" && a.size == 7 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { _ ->
                        val port = a[3].toIntOrNull(); val sec = a[5].toIntOrNull(); val max = a[6].toIntOrNull()
                        if (!Regex("[A-Za-z0-9_.-]{1,16}").matches(a[2]) || port !in 1..65535 || !Regex("-|([0-9a-f]{2})+").matches(a[4]) || sec !in 1..120 || max !in 1..4000) "err bad-args"
                        else "ok " + pcapExec(a[2], port!!, a[4], sec!!, max!!)
                    }
                }
                // pfind <pkg> <pid> <patHex> <max> <fromHex> <toHex> <afterHex> [<moduloHex>]
                a[0] == "pfind" && a.size in 8..9 -> dataRead(a[1]) { dir ->
                    withAppUid(dir) { uid ->
                        val pid = ProcMem.parsePid(a[2]); val max = a[4].toIntOrNull()?.takeIf { it >= 0 }
                        val from = ProcMem.parseAddr(a[5]); val to = ProcMem.parseAddr(a[6]); val after = ProcMem.parseAddr(a[7])
                        val mod = a.getOrNull(8)?.let { DataDirReader.hexToString(it) ?: "" }  // "" = hex inválido
                        val pat = ProcMem.parseHexBytes(a[3])
                        if (pid == null || max == null || from == null || to == null || after == null || mod == "") "err bad-args"
                        else if (pat == null || pat.size > 256) "err bad-pattern"
                        else procMem.pfind(pid, uid, pat, max, from, to, after, mod)
                    }
                }
                a[0] == "status" && a.size == 1 -> "ok " + registry.all().keys.map { it.removePrefix(WrapRegistry.PREFIX) }.sorted().joinToString(",")
                else -> "err bad-command"
            }
        } catch (e: Exception) {
            "err ${e.javaClass.simpleName}: ${e.message}".replace('\n', ' ')
        }
    }

    /** uid de la app dueña de [dir]; solo uids de aplicación (nunca root/system: dejarían leer system_server). */
    private class HwbpArgs(val pid: Int, val addr: Long, val count: Int, val tmo: Int, val len: Int, val ret: Boolean)

    /** Valida `<cmd> <pkg> <pid> <addr> <type> <count> <tmo> <len> <derefHex|-> <ret>` (a[0..9]); null si algo no vale. */
    private fun hwbpArgs(a: List<String>, maxTmo: Int): HwbpArgs? {
        val pid = ProcMem.parsePid(a[2]); val addr = ProcMem.parseAddr(a[3])
        val count = a[5].toIntOrNull(); val tmo = a[6].toIntOrNull(); val len = a[7].toIntOrNull()
        val ret = when (a[9]) { "0" -> false; "1" -> true; else -> return null }
        if (pid == null || addr == null || a[4] !in listOf("x", "w", "rw") || count !in 1..64 || tmo !in 1..maxTmo || len !in listOf(1, 2, 4, 8)) return null
        if (!Regex("-|([0-9a-f]{2}){1,512}").matches(a[8])) return null
        return HwbpArgs(pid, addr, count!!, tmo!!, len!!, ret)
    }

    private fun withAppUid(dir: File, f: (Int) -> String): String {
        val uid = appUid(dir) ?: return "err not-installed"
        return if (ProcMem.isAppUid(uid)) f(uid) else "err not-app-uid"
    }

    /** Lectura solo-lectura del data dir de [pkg] (solo apps habilitadas): [f] recibe el directorio. */
    private fun dataRead(pkg: String, f: (File) -> String): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        if (pkg !in allowlist()) return "err not-enabled"
        val dir = File(dataRoot, pkg)
        if (!dir.isDirectory) return "err not-installed"
        return try { f(dir) } catch (e: IllegalArgumentException) { "err ${e.message}".replace('\n', ' ') }
            catch (e: org.xml.sax.SAXException) { "err xml-invalido" }
    }

    /** Valor original de perf_event_paranoid mientras lo tenemos en -1 (null = no lo tocamos). */
    private var perfOriginal: String? = null
    private val perfLock = Any()

    /** Baja paranoid a -1 solo cuando un gancho nativo `--hw` lo pide; se recuerda el original para [restorePerf]. */
    private fun perfOn(): String = synchronized(perfLock) {
        if (perfOriginal == null) {
            val cur = readPerf() ?: return "ok"  // kernel sin el archivo: nada que hacer
            if (cur != "-1") {
                // antes de bajarlo: un daemon muerto lo deja para el siguiente; sin ese registro no se toca el kernel
                if (runCatching { perfOrigFile.writeText(cur) }.isFailure) return "err perf: no se pudo guardar el valor original"
                if (!writePerf("-1")) { runCatching { perfOrigFile.delete() }; return "err perf: no se pudo bajar perf_event_paranoid" }
                perfOriginal = cur
            }
        }
        "ok"
    }

    // app_process no corre el shutdown hook con SIGTERM/SIGKILL: el original también queda en el directorio privado (root 700).
    private val perfOrigFile get() = File("$scriptDir/perf.orig")

    /** Devuelve paranoid al valor original (`perf off`, salida del daemon). */
    fun restorePerf(): Boolean = synchronized(perfLock) {
        val v = perfOriginal ?: return true
        if (!writePerf(v)) return false
        perfOriginal = null
        runCatching { perfOrigFile.delete() }
        true
    }

    /** Al arrancar: si el daemon anterior murió con paranoid bajado, devuelve el original que dejó guardado. */
    fun recoverPerf() = synchronized(perfLock) {
        val v = runCatching { perfOrigFile.readText().trim() }.getOrNull() ?: return@synchronized
        // sin restaurar: queda en el archivo y en perfOriginal, así `perf off` o la salida lo reintentan
        if (v.isNotEmpty() && v != "-1" && !writePerf(v)) { perfOriginal = v; return@synchronized }
        runCatching { perfOrigFile.delete() }
    }

    fun cleanupStale() = cleanupStale(shell, registry, scriptDir)

    private fun clearWrap(prop: String) = clearWrap(shell, registry, prop)

    private fun stop(pkg: String): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        clearPackageWraps(pkg)
        bumpGeneration(pkg)  // los watchers de hijos pendientes de este pkg quedan obsoletos
        shell.run("am", "force-stop", pkg)
        return "ok"
    }

    /** Limpia `wrap.<pkg>`, `wrap.<pkg>:*` y los de los procesos elegidos antes. */
    private fun clearPackageWraps(pkg: String) = synchronized(lock) {
        // setprop con "" CREA la propiedad si no existía: en un teléfono eso deja un wrap.<pkg> vacío visible al anti-tamper
        if ("wrap.$pkg" in registry.all() || shell.run("getprop", "wrap.$pkg").out.isNotBlank()) clearWrap("wrap.$pkg")
        val props = registry.all().keys.filter { it.startsWith("wrap.$pkg:") } + (chosen.remove(pkg) ?: emptyList()).map { "wrap.$it" }
        props.distinct().forEach { clearWrap(it) }
    }

    /**
     * [cfg]: archivo de arranque que llegó en el pedido. El daemon escribe su propia copia (CREATE_NEW, nombre único, 644)
     * en su carpeta de root y la borra al terminar: nunca lee ni mueve archivos de las carpetas del Inspector, y entre
     * lanzamientos no queda ninguno en disco (un cfg viejo no puede aplicarse a un `launch` posterior).
     */
    private fun launch(pkg: String, trace: Boolean, include: List<String>, exc: Int, cfg: String? = null, procs: List<String> = emptyList(), nativeTls: Boolean = false, traceMain: Boolean = false, webviewDbg: Boolean = false, memCap: String = "", late: Boolean = false): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        val plan = ProcPlan.plan(pkg, procs, scriptDir).getOrElse { return "err ${it.message}" }
        if (shell.run("pm", "path", pkg).let { it.code != 0 || !it.out.contains("package:") }) return "err not-installed"
        if (pkg !in allowlist()) return "err not-enabled"
        // Teléfono real: camino sigiloso (attach-agent + .so borrado). El emulador sigue con `wrap` tal cual, sin
        // chequear ABI (una app solo-x86 corre en el AVD; el chequeo de 32 bits es solo del camino físico).
        if (!StealthLaunch.isEmulator(shell)) {
            if (StealthLaunch.is32BitApp(shell, pkg)) return "err abi"  // el agente solo existe para arm64/x86_64
            return stealthLaunch(pkg, trace, include, exc, cfg, procs, nativeTls, traceMain, webviewDbg, memCap, late)
        }
        clearPackageWraps(pkg)  // nada armado por un lanzamiento previo (p. ej. un :remoto que ya no se pidió)
        val agentPath = stageAgent() ?: return "err no-agent-path"
        val main = plan[0]
        var success = false
        val cfgPath = cfg?.let { "$scriptDir/launch-$pkg.${System.nanoTime()}.cfg" }
        try {
            if (cfg != null) {
                writeFile(cfgPath!!, cfg)
                if (shell.run("chmod", "644", cfgPath).code != 0) return "err cfg-chmod"
            }
            // Secundarios sin cfg (se borra al abrir el principal): inc= en el script; el Inspector manda filtros/ganchos al conectar.
            for (w in plan) {
                writeFile(w.script, WrapScript.build(agentPath, AgentOptions(inspectorUid, w.process, trace, include, exc, if (w === main) cfgPath else null, nativeTls, traceMain, webviewDbg, memCap)))
                shell.run("chmod", "755", w.script)
            }
            registry.add(main.prop, null)
            // setprop falla p. ej. si el valor pasa de 91 caracteres (PROP_VALUE_MAX): sin wrap no hay agente.
            if (shell.run("setprop", main.prop, main.script).code != 0) return "err setprop"
            val previous = pids(pkg)  // un pid viejo que sigue vivo un instante tras force-stop no cuenta
            shell.run("am", "force-stop", pkg)
            // Secundarios después del force-stop: sweep no puede confundir el socket del proceso viejo con el nuevo.
            val warn = mutableListOf<String>()
            synchronized(lock) {
                chosen[pkg] = procs
                val unix = if (plan.size > 1) shell.run("cat", "/proc/net/unix").out else ""
                for (w in plan.drop(1)) {
                    ignoredPids[w.prop] = pids(w.process).filter { hasAgentSocket(unix, it) }.toSet()
                    registry.add(w.prop, nowMs() + secondaryTtlMs)
                    if (shell.run("setprop", w.prop, w.script).code != 0) { warn += w.process; clearWrap(w.prop) }
                }
            }
            val comp = launcher(pkg) ?: return "err no-launcher"
            val st = shell.run("am", "start", "-n", comp)
            if (st.code != 0 || StealthLaunch.amRefused(st.out)) return "err am-start ${st.out.trim().take(120)}".replace('\n', ' ')
            val deadline = System.currentTimeMillis() + agentWaitMs
            var round = 0
            while (true) {
                val pid = pids(pkg).firstOrNull { it !in previous } ?: 0
                if (pid > 0) {
                    if (hasAgentSocket(shell.run("cat", "/proc/net/unix").out, pid)) {
                        success = true
                        return "ok $pid" + warn.joinToString("") { " warn=$it" }
                    }
                    // El agente deja "inactivo: motivo=..." en logcat cuando no se activa (cmdline, jvmti, ...).
                    if (round % 4 == 0) inactiveReason(pid)?.let { return "err agent-inactive $pid $it" }
                }
                if (System.currentTimeMillis() >= deadline) return if (pid > 0) "err agent-no-socket $pid" else "err agent-timeout"
                round++
                Thread.sleep(500)
            }
        } finally {
            clearWrap(main.prop)
            // Si el lanzamiento falló, los secundarios no deben quedar armados hasta que venzan.
            if (!success) synchronized(lock) { plan.drop(1).forEach { clearWrap(it.prop) } }
            if (cfgPath != null) shell.run("rm", "-f", cfgPath)
        }
    }

    /**
     * Inyección sigilosa para teléfonos reales (fase 8, Task 8): NUNCA `wrap` (la propiedad `wrap.<pkg>` la detecta el
     * anti-tamper). Como el camino `wrap`, primero limpia cualquier `wrap.<pkg>` viejo y hace `force-stop` (evita un
     * doble attach a un proceso ya instrumentado). Con API 28+ y `ro.debuggable=1` ([StealthLaunch.bindAttach]) la app se lanza
     * con `am start --attach-agent-bind` y el agente entra en bindApplication, antes del código de la app ([bindLaunch]); si no (o si
     * `am start` rechaza la opción: una línea de salida que empieza por Error/Exception, no el eco del componente), la app arranca normal y el agente se adjunta tarde con `attach-agent` a su pid ([attachAgentToPid]).
     * En ambos, el `.so` se borra SOLO tras confirmar que la app ya lo cargó (socket `@inspector.<pid>`), porque el attach es
     * oneway: el mapeo sigue vivo y `/proc/<pid>/maps` lo muestra como "(deleted)". El Zygote ya trae JVMTI precargado.
     *
     * Dónde se monta el agente (clave bajo SELinux Enforcing). `untrusted_app` NO puede mmap/ejecutar un `shell_data_file`
     * (ni transitar `/data/local/tmp`); SÍ puede leer+ejecutar `apk_data_file` (su propia carpeta de libs nativas, de
     * donde ya carga sus `.so`) y /data está en su `permitted_path` del linker. Un tipo propio (`inspector_file`) NO es
     * confiable: en MIUI/HyperOS la política se recarga tras el arranque y descarta el parche de `magiskpolicy` (el xattr
     * queda pero el tipo no está en la política viva → `avc denied search tcontext=unlabeled`). Por eso:
     * 1. Se resuelve la carpeta de libs de la app ([StealthLaunch.nativeLibDir], `apk_data_file`).
     * 2. Se copia ahí el `libinspector.so` FRESCO del build con nombre único; `chcon` al contexto de un `.so` hermano
     *    (`apk_data_file`) y `chmod 644`.
     * 3. Esa ruta real lleva `==` (`/data/app/~~X==/pkg-Y==/lib/...`) y el attach corta el arg en el PRIMER `=`, así
     *    que se adjunta por un **symlink de ruta limpia** `/data/data/<pkg>/iv_<N>.so` → el `.so` real. No es bind-mount:
     *    las apps corren en mount namespaces privados y un bind-mount de root en el ns global no se ve dentro de la app; un
     *    symlink es un objeto de FS visible en todos lados. El symlink va en el data dir de la app (no en `/data/`, donde
     *    heredaría `system_data_root_file` que la app no puede leer → `avc denied read` → "not found") y se le pone con
     *    `chcon -h` el contexto del data dir (`app_data_file:...categorías`). El linker sigue el symlink; el realpath (bajo
     *    /data ⊂ permitted_path, tipo `apk_data_file`) lo lee y ejecuta la app.
     * 4. En `finally` (tras la espera del socket o el timeout) se borran el symlink y el `.so` montado. El truco del
     *    unlink sigue valiendo: la app ya lo tiene mmapeado → `maps` muestra el realpath como `(deleted)`.
     *
     * `ro.debuggable`: el mecanismo REAL es el módulo Magisk, que lo fija en 1 ANTES del arranque (AMS cachea
     * `Build.IS_DEBUGGABLE`, static final). El toggle de acá es un fallback best-effort SOLO para un dispositivo nuevo
     * cuyo global venga en 0 (en builds `user` puede no surtir efecto), y solo en el attach tardío: el bind nunca se intenta con
     * `ro.debuggable=0`. Se restaura en `finally` al valor leído y, si la lectura falla, no se toca. Si ya viene en 1 (caso del
     * Redmi), no se toca.
     *
     * `procs=` en físico (Task 2b): tras adjuntar al principal, cada proceso pedido (p. ej. `:streaming`) se vigila
     * en un watcher propio ([watchAndAttachChild]) que espera su pid (puede spawnear mucho después, al dar Play) y
     * reusa la misma secuencia de attach ([attachAgentToPid]). No bloquea el `ok` del principal.
     */
    private fun stealthLaunch(pkg: String, trace: Boolean, include: List<String>, exc: Int, cfg: String?, procs: List<String>, nativeTls: Boolean = false, traceMain: Boolean = false, webviewDbg: Boolean = false, memCap: String = "", late: Boolean = false): String {
        clearPackageWraps(pkg)  // en físico nunca debe quedar un wrap.<pkg> (detectable) de un lanzamiento previo
        val gen = bumpGeneration(pkg)  // invalida watchers de un launch anterior del mismo pkg
        val deadline = System.currentTimeMillis() + agentWaitMs  // un solo plazo por launch (el cliente espera LAUNCH_TIMEOUT_MS)
        // Anti-tamper (packer tipo SecNeo/DexHelper): adjuntar al proceso YA VIVO y asentado (p. ej. en Login, tras
        // pasar el detector del splash) SIN force-stop ni relanzar. Se activa por el flag `late` o auto-detectando el
        // packer en las libs de la app. Apps normales (sin packer y sin flag) siguen el camino de siempre.
        if (late || StealthLaunch.isAntiTamperApp(libNamesOf(pkg)))
            return goLate(pkg, gen, deadline, trace, include, exc, cfg, nativeTls, traceMain, webviewDbg, memCap, procs.isNotEmpty())
        if (pids(pkg).isNotEmpty()) shell.run("am", "force-stop", pkg)  // sin doble attach a un proceso ya vivo
        // pids previos de cada hijo (como `previous` del principal): un pid viejo que sobrevive al force-stop no cuenta.
        val childPrevious = procs.associateWith { pids(it).toSet() }
        val agentPath = stageAgent() ?: return "err no-agent-path"
        val libDir = StealthLaunch.nativeLibDir(shell, pkg) ?: return "err nativelib-dir"
        val comp = launcher(pkg) ?: return "err no-launcher"
        val dataDir = "/data/data/$pkg"                // data dir de la app (app_data_file, que la app sí lee)
        // El cfg vive en el data dir de la app: untrusted_app no puede leer /data/local/tmp (shell_data_file).
        val n = System.nanoTime()
        val cfgPath = cfg?.let { "$dataDir/iv_$n.cfg" }
        try {
            if (cfg != null) {
                // El data dir es de la app: entre crear y etiquetar puede cambiar el cfg por un symlink a otro archivo.
                // Nada por ruta sigue enlaces: el 644 lo pone writeNew sin seguirlos y chcon -h etiqueta el enlace mismo.
                writeFile(cfgPath!!, cfg)
                val ctx = shell.run("stat", "-c", "%C", dataDir).out.trim()  // mismo contexto SELinux que el data dir
                if (ctx.isNotEmpty()) shell.run("chcon", "-h", ctx, cfgPath)
            }
            val previous = pids(pkg)  // un pid viejo que sobrevive un instante al force-stop no cuenta
            val opts = AgentOptions(inspectorUid, pkg, trace, include, exc, cfgPath, nativeTls, traceMain, webviewDbg, memCap).encode()
            fun lateAttach(): String {
                val st = shell.run("am", "start", "-n", comp)
                if (st.code != 0 || StealthLaunch.amRefused(st.out)) return "err am-start ${st.out.trim().take(120)}".replace('\n', ' ')
                val pid = waitNewPid(pkg, previous, deadline) ?: return "err agent-timeout"
                return attachAgentToPid(pid, opts, libDir, agentPath, dataDir, deadline)
            }
            // bajo `lock`: otro launch puede tener ro.debuggable en 1 de forma temporal (attachAgentToPid); leído así siempre es el real
            val bind = synchronized(lock) { StealthLaunch.bindAttach(shell) }
            val result = (if (bind) bindLaunch(pkg, comp, opts, libDir, agentPath, dataDir, previous, deadline) else null) ?: lateAttach()
            if (result.startsWith("ok")) {
                // Procesos hijos (p. ej. ":streaming"): pueden spawnear mucho después (al dar Play). No bloquea el
                // retorno del principal: cada uno se adjunta en su propio watcher acotado a childWaitMs.
                for (proc in procs) watchAndAttachChild(pkg, gen, proc, childPrevious[proc] ?: emptySet(), libDir, agentPath, dataDir, trace, include, exc, nativeTls, traceMain, webviewDbg, memCap)
            }
            return result
        } finally {
            if (cfgPath != null) shell.run("rm", "-f", cfgPath)
        }
    }

    /** Nombres de los `.so` del dir de libs de la app (para auto-detectar packers); vacío si no se puede listar. */
    private fun libNamesOf(pkg: String): List<String> {
        val dir = StealthLaunch.nativeLibDir(shell, pkg) ?: return emptyList()
        val r = shell.run("ls", dir)
        return if (r.code != 0) emptyList() else r.out.split(Regex("\\s+")).map { it.trim() }.filter { it.endsWith(".so") }
    }

    /**
     * Camino anti-tamper: adjunta al proceso vivo y asentado SIN force-stop ni bind. Si la app ya corre usa su pid; si
     * no, la lanza con `am start` (sin force-stop) y espera su pid; en ambos casos [waitSettled] espera a que asiente
     * antes de inyectar. Si el pid ya trae el agente (reconnect previo) no re-inyecta. No atiende `procs=` (los hijos de
     * una app con packer no se cubren aquí; caso no pedido).
     */
    private fun goLate(pkg: String, gen: Int, deadline: Long, trace: Boolean, include: List<String>, exc: Int, cfg: String?, nativeTls: Boolean, traceMain: Boolean, webviewDbg: Boolean, memCap: String, procsIgnored: Boolean): String {
        val agentPath = stageAgent() ?: return "err no-agent-path"
        val libDir = StealthLaunch.nativeLibDir(shell, pkg) ?: return "err nativelib-dir"
        val dataDir = "/data/data/$pkg"
        val running = pids(pkg)
        val wasRunning = running.isNotEmpty()
        val pid = running.firstOrNull() ?: run {
            val comp = launcher(pkg) ?: return "err no-launcher"
            val st = shell.run("am", "start", "-n", comp)  // sin force-stop: no reiniciamos la app
            if (st.code != 0 || StealthLaunch.amRefused(st.out)) return "err am-start ${st.out.trim().take(120)}".replace('\n', ' ')
            waitNewPid(pkg, running, deadline) ?: return "err agent-timeout"
        }
        // Si la app YA corría, pasó su splash: basta un margen pid-estable (no exigir foreground, que colgaría
        // ~settleWaitMs a una app ya viva en background). Si la lanzamos nosotros, esperar a que llegue a foreground.
        val settled = if (wasRunning) { Thread.sleep(settleMarginMs); generation[pkg] == gen && pid in pids(pkg) } else waitSettled(pkg, pid, gen, deadline)
        if (!settled) return "err no-settle $pid"
        val tail = if (procsIgnored) " procs-ignored" else ""  // goLate no atiende procs=; que el cliente lo sepa
        if (agentSocketOwned(pid)) return "ok $pid$tail"  // ya instrumentado (p. ej. reconnect previo)
        val cfgPath = cfg?.let { "$dataDir/iv_${System.nanoTime()}.cfg" }
        if (cfgPath != null) {
            writeFile(cfgPath, cfg)
            val ctx = shell.run("stat", "-c", "%C", dataDir).out.trim()  // mismo contexto SELinux que el data dir
            if (ctx.isNotEmpty()) shell.run("chcon", "-h", ctx, cfgPath)
        }
        val opts = AgentOptions(inspectorUid, pkg, trace, include, exc, cfgPath, nativeTls, traceMain, webviewDbg, memCap).encode()
        return try { attachAgentToPid(pid, opts, libDir, agentPath, dataDir, deadline).let { if (it.startsWith("ok")) it + tail else it } } finally { if (cfgPath != null) shell.run("rm", "-f", cfgPath) }
    }

    /**
     * Espera a que [pkg]/[pid] asiente antes del attach (el agente entra cuando el anti-tamper ya no barre el splash):
     * cuando el paquete enfocado es [pkg], da un margen ([settleMarginMs]) y adjunta si el pid sigue vivo. Devuelve
     * false si el pid muere (crash de su propio anti-tamper), si vence [settleWaitMs], o si una generación más nueva
     * toma el relevo. Al vencer el plazo con el pid vivo adjunta igual (best-effort).
     */
    private fun waitSettled(pkg: String, pid: Int, gen: Int, launchDeadline: Long): Boolean {
        val deadline = minOf(System.currentTimeMillis() + settleWaitMs, launchDeadline)
        while (generation[pkg] == gen) {
            if (pid !in pids(pkg)) return false  // el proceso murió (p. ej. su propio anti-tamper lo tumbó)
            if (StealthLaunch.focusedPackage(shell.run("dumpsys", "activity", "activities").out) == pkg) {
                Thread.sleep(settleMarginMs)     // margen para que el arranque asiente (login, no un splash a medias)
                return pid in pids(pkg)
            }
            if (System.currentTimeMillis() >= deadline) return pid in pids(pkg)  // best-effort al vencer el plazo
            Thread.sleep(300)
        }
        return false  // una generación más nueva tomó el relevo
    }

    /**
     * Secuencia por-pid de la inyección sigilosa (stage del `.so` → symlink de ruta limpia → `attach-agent` →
     * espera de `@inspector.<pid>` → limpieza), reutilizada para el proceso principal y para cada hijo de `procs=`.
     * Usa un `.so`/symlink únicos por pid (`System.nanoTime()`) para no pisar el de otro proceso en paralelo.
     */
    /** Primer pid de [pkg] que no estaba en [previous], esperando hasta [agentWaitMs]; null si no aparece. */
    private fun waitNewPid(pkg: String, previous: List<Int>, deadline: Long): Int? {
        while (true) {
            pids(pkg).firstOrNull { it !in previous }?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(500)
        }
    }

    /** Monta el `.so` en la carpeta de libs de la app ([staged]) y su symlink de ruta limpia ([link]); "" = listo, si no el error. */
    private fun stageLink(staged: String, link: String, libDir: String, agentPath: String, dataDir: String): String {
        if (shell.run("cp", agentPath, staged).code != 0) return "err cp-agent"
        shell.run("chcon", StealthLaunch.siblingSoContext(shell, libDir), staged)  // mismo contexto apk_data_file que un hermano
        shell.run("chmod", "644", staged)
        if (shell.run("ln", "-sf", staged, link).code != 0) return "err symlink"  // ruta limpia para el attach
        // El symlink debe quedar con el contexto del data dir (app_data_file:...categorías): la app lee su propio
        // lnk_file. -h etiqueta el symlink, no el destino. (/data/<x>.so heredaba system_data_root_file, que
        // untrusted_app no puede leer → avc denied read → "not found".)
        val dataCtx = shell.run("stat", "-c", "%C", dataDir).out.trim()
        if (dataCtx.isNotEmpty()) shell.run("chcon", "-h", dataCtx, link)
        return ""
    }

    // shortcut: solo por nombre; un squatter del nombre @inspector.<pid> causa como mucho un fallo de attach (los clientes
    // rechazan al impostor por peer uid). Conectar para verificar el peer NO sirve: el agente lo trataría como cliente (connected/
    // disconnected), perdería la traza del arranque y borraría los hooks nativos pre-armados.
    private fun agentSocketOwned(pid: Int): Boolean = hasAgentSocket(shell.run("cat", "/proc/net/unix").out, pid)

    /** `attach-agent` es oneway: espera a que la app haga dlopen (socket `@inspector.<pid>`) ANTES de borrar el .so. */
    private fun waitSocket(pid: Int, deadline: Long): String {
        while (true) {
            if (agentSocketOwned(pid)) return "ok $pid"
            if (System.currentTimeMillis() >= deadline) return "err agent-no-socket $pid"
            Thread.sleep(500)
        }
    }

    /**
     * Adjunta durante bindApplication (`am start --attach-agent-bind`, API 28+): el agente entra antes de `Application.onCreate` y de
     * cargar las clases de la app, así las vigilancias y los contenedores del cfg ven las escrituras tempranas (con `attach-agent` a
     * un pid ya vivo entraba ~0,7 s tarde en el Redmi). Mismo `.so` montado y symlink que [attachAgentToPid], borrados tras el socket.
     * ART lo carga dos veces (una antes del bind con cmdline `<pre-initialized>`, que el agente descarta como "inactivo"; otra en el
     * bind, la buena). null = `am start` rechazó la opción o no se pudo montar: el llamador sigue con el attach tardío.
     */
    private fun bindLaunch(pkg: String, comp: String, opts: String, libDir: String, agentPath: String, dataDir: String, previous: List<Int>, deadline: Long): String? {
        val n = System.nanoTime()
        val staged = "$libDir/libnative_metrics_$n.so"
        val link = "$dataDir/nm_$n.so"
        try {
            if (stageLink(staged, link, libDir, agentPath, dataDir).isNotEmpty()) return null
            val st = shell.run("am", "start", "--attach-agent-bind", "$link=$opts", "-n", comp)
            if (st.code != 0 || StealthLaunch.amRefused(st.out)) return null
            val pid = waitNewPid(pkg, previous, deadline) ?: return "err agent-timeout"
            return waitSocket(pid, deadline)
        } finally {
            shell.run("rm", "-f", link)
            shell.run("rm", "-f", staged)  // borrar: un .so extra en el libDir lo detecta el DigestGenerator de la app
        }
    }

    private fun attachAgentToPid(pid: Int, opts: String, libDir: String, agentPath: String, dataDir: String, deadline: Long = System.currentTimeMillis() + agentWaitMs): String {
        val n = System.nanoTime()
        val staged = "$libDir/libnative_metrics_$n.so"  // apk_data_file; la ruta real lleva '=='
        val link = "$dataDir/nm_$n.so"                   // symlink de ruta limpia (sin '=') que apunta al .so montado
        try {
            stageLink(staged, link, libDir, agentPath, dataDir).let { if (it.isNotEmpty()) return it }
            // Serializado: dos launches a la vez no pueden pisarse el toggle de ro.debuggable (uno restaura mientras el
            // otro adjunta). Se restaura SOLO si lo encendimos nosotros (lectura == "0"); lectura fallida/otra: no se toca.
            var restored = true
            val attach = synchronized(lock) {
                val read = shell.run("getprop", "ro.debuggable")
                val toggled = read.code == 0 && read.out.trim() == "0"
                if (toggled) shell.run("resetprop", "ro.debuggable", "1")
                try {
                    shell.run("cmd", "activity", "attach-agent", "$pid", "$link=$opts")
                } finally {
                    // ro.debuggable=1 olvidado hace depurable todo el sistema (y el siguiente launch elegiría bind-attach)
                    if (toggled) restored = (1..3).any { shell.run("resetprop", "ro.debuggable", "0").code == 0 }
                }
            }
            if (!restored) return "err ro.debuggable quedó en 1 (resetprop falló): restáuralo con su -c 'resetprop ro.debuggable 0'"
            if (attach.code != 0 || StealthLaunch.amRefused(attach.out)) return "err attach-agent ${attach.out.trim().take(120)}".replace('\n', ' ')
            return waitSocket(pid, deadline)  // antes de borrar el symlink (ver finally)
        } finally {
            // Anti-tamper (libranger) marca inyección si ve una lib ejecutable "(deleted)" en maps.
            // Borramos SOLO el symlink; el .so stageado queda en disco → en maps aparece con ruta limpia, no "(deleted)".
            // shortcut: deja un .so por lanzamiento en el libDir de la app; limpiar stale en el próximo launch.
            shell.run("rm", "-f", link)
        }
    }

    /**
     * Watcher acotado (Task 2b) para un proceso hijo de `procs=` en físico (p. ej. `com.example.app2:streaming`): el
     * proceso puede spawnear mucho después del principal (al dar Play), así que espera su pid hasta [childWaitMs]
     * en un hilo propio ([runAsync]) sin bloquear el `ok` del principal. Sin `cfg` (solo el principal lo recibe,
     * igual que los secundarios del camino `wrap` de emulador) y sin doble attach si ya tiene `@inspector.<pid>`.
     */
    private fun watchAndAttachChild(
        pkg: String, gen: Int, proc: String, previous: Set<Int>, libDir: String, agentPath: String, dataDir: String,
        trace: Boolean, include: List<String>, exc: Int, nativeTls: Boolean, traceMain: Boolean, webviewDbg: Boolean, memCap: String = "",
    ) = runAsync {
        // Sin try/catch el hilo moriría en silencio y se perdería el attach.
        runCatching {
            val current = { generation[pkg] == gen }
            val deadline = System.currentTimeMillis() + childWaitMs
            var pid = 0
            while (pid == 0) {
                if (!current()) { System.err.println("procs: watcher de $proc obsoleto (relanzado/detenido)"); return@runCatching }
                pid = pids(proc).firstOrNull { it !in previous } ?: 0
                if (pid == 0) {
                    if (System.currentTimeMillis() >= deadline) { System.err.println("procs: $proc no apareció en ${childWaitMs}ms"); return@runCatching }
                    Thread.sleep(childPollMs)
                }
            }
            val opts = AgentOptions(inspectorUid, proc, trace, include, exc, null, nativeTls, traceMain, webviewDbg, memCap).encode()
            // Check + attach atómicos respecto a otros watchers; la generación se re-chequea ya dentro.
            val msg = synchronized(childLock) {
                when {
                    !current() -> "watcher de $proc obsoleto (relanzado/detenido)"
                    hasAgentSocket(shell.run("cat", "/proc/net/unix").out, pid) -> "$proc ($pid) ya tenía agente"
                    else -> "${attachAgentToPid(pid, opts, libDir, agentPath, dataDir)} ($proc)"
                }
            }
            System.err.println("procs: $msg")
        }.onFailure { System.err.println("procs: error en watcher de $proc: ${it.message}") }
    }

    /** `ok <pid>:<proceso>,…` de los procesos del paquete (principal y elegidos) que ya tienen `@inspector.<pid>`. */
    private fun agents(pkg: String): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        val names = (listOf(pkg) + (chosen[pkg] ?: emptyList()) + registry.all().keys.map { it.removePrefix(WrapRegistry.PREFIX) }
            .filter { it.startsWith("$pkg:") }).distinct()
        val unix = shell.run("cat", "/proc/net/unix").out
        val found = names.flatMap { n -> pids(n).filter { hasAgentSocket(unix, it) }.map { "$it:$n" } }
        return "ok " + found.joinToString(",")
    }

    /** Limpia los wrap secundarios vencidos o cuyo proceso ya abrió su agente (se llama cada 5 s). */
    fun sweep() = synchronized(lock) {
        val secondary = registry.all().filter { it.value != null }
        if (secondary.isEmpty()) return@synchronized
        val expired = registry.expired(nowMs()).toSet()
        val unix = shell.run("cat", "/proc/net/unix").out
        for (prop in secondary.keys) {
            val old = ignoredPids[prop] ?: emptySet()
            if (prop in expired || pids(prop.removePrefix(WrapRegistry.PREFIX)).any { it !in old && hasAgentSocket(unix, it) }) {
                clearWrap(prop); ignoredPids.remove(prop)
            }
        }
    }

    /**
     * ART corta `-agentpath:` en el primer '=' y la ruta del APK lleva "==" (~~xxx==/pkg-yyy==): se copia el
     * agente a una ruta sin '=' en el directorio root del daemon. tmp + mv: una app que ya lo tiene mapeado no se rompe.
     */
    private fun stageAgent(): String? {
        val src = agentPath() ?: return null
        val dst = "$scriptDir/libinspector.so"
        val tmp = "$dst.${System.nanoTime()}.tmp"  // unico: dos launches a la vez no comparten temporal
        val ok = shell.run("cp", src, tmp).code == 0 && shell.run("chmod", "644", tmp).code == 0 &&
            shell.run("mv", "-f", tmp, dst).code == 0
        return if (ok) dst else null
    }

    private fun agentPath(): String? {
        if (verifiedAgent != null) return verifiedAgent
        val apk = shell.run("pm", "path", "com.lordmacu.inspector").out.trim().removePrefix("package:")
        if (!apk.startsWith("/")) return null
        val abi = shell.run("getprop", "ro.product.cpu.abi").out.trim()
        // shortcut: ABI del dispositivo, no el de la app objetivo; revisar si hay apps 32-bit.
        val dir = if (abi.startsWith("arm64")) "arm64" else "x86_64"
        return apk.substringBeforeLast('/') + "/lib/$dir/libinspector.so"
    }

    private fun pids(pkg: String): List<Int> =
        shell.run("pidof", pkg).out.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.filter { it > 0 }

    private fun inactiveReason(pid: Int): String? =
        INACTIVE.find(shell.run("logcat", "-d", "--pid=$pid", "-s", "inspector:I").out)?.groupValues?.get(1)

    private fun launcher(pkg: String): String? =
        shell.run("cmd", "package", "resolve-activity", "--brief", "-c", "android.intent.category.LAUNCHER", pkg)
            .out.lines().map { it.trim() }.lastOrNull { it.contains('/') }

    companion object {
        internal val HWBP_TOKEN = Regex("[0-9]+:hwbp-[0-9]+[.]ndjson")
        const val SCRIPT_DIR = "/data/local/tmp/inspectord"
        const val DATA_DIR = "/data/data/com.lordmacu.inspector"
        const val PERF_FILE = "/proc/sys/kernel/perf_event_paranoid"
        /** Tope del archivo de arranque (el agente lee a lo sumo esto: agent/src/launchcfg.h kLaunchMaxBytes). */
        const val MAX_CFG_BYTES = 256 * 1024

        /** UTF-8 estricto (null si hay secuencias inválidas). */
        fun decodeUtf8Strict(b: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { null }

        /** `cfg=<n>` del pedido + su cuerpo: 1..[MAX_CFG_BYTES] bytes, exactamente n, UTF-8 válido; si no, null. */
        fun decodeCfg(n: Int?, body: ByteArray?): String? =
            if (n == null || n !in 1..MAX_CFG_BYTES || body == null || body.size != n) null else decodeUtf8Strict(body)

        /** n de `cfg=<n>` en una línea `launch …`; null si no lo trae. */
        fun cfgLength(line: String): Int? {
            val a = line.trim().split(Regex("\\s+"))
            if (a.firstOrNull() != "launch") return null
            var k = 3  // mismo orden que handle: exc=, main=1, procs=, nativetls=1, webviewdbg=1, memcap=, late=1, cfg=
            if (a.getOrNull(k)?.startsWith("exc=") == true) k++
            if (a.getOrNull(k) == "main=1") k++
            if (a.getOrNull(k)?.startsWith("procs=") == true) k++
            if (a.getOrNull(k) == "nativetls=1") k++
            if (a.getOrNull(k) == "webviewdbg=1") k++
            if (a.getOrNull(k)?.startsWith("memcap=") == true) k++
            if (a.getOrNull(k) == "late=1") k++
            return a.getOrNull(k)?.takeIf { it.startsWith("cfg=") }?.removePrefix("cfg=")?.toIntOrNull()
        }

        /**
         * Un pedido: la línea (≤ 8192 bytes) y, si es `launch … cfg=<n>` con n en 1..[MAX_CFG_BYTES], los n bytes que la
         * siguen (null si el cliente cortó antes). Un n fuera de rango no se lee: `handle` responde `err bad-cfg`. El cuerpo
         * se lee por bloques (la memoria crece con lo que llega, no con lo anunciado).
         */
        fun readRequest(input: java.io.InputStream): Pair<String, ByteArray?>? {
            val line = readBoundedLine(input, 8192) ?: return null
            val n = cfgLength(line)?.takeIf { it in 1..MAX_CFG_BYTES } ?: return line to null
            val out = java.io.ByteArrayOutputStream(minOf(n, 8192))
            val chunk = ByteArray(8192)
            while (out.size() < n) {
                val k = input.read(chunk, 0, minOf(chunk.size, n - out.size()))
                if (k < 0) return line to null
                out.write(chunk, 0, k)
            }
            return line to out.toByteArray()
        }

        /** `relay <pid>` → pid (> 0), o null si la línea no es exactamente eso. */
        fun relayPid(line: String): Int? {
            val a = line.trim().split(Regex("\\s+"))
            return if (a.size == 2 && a[0] == "relay") a[1].toIntOrNull()?.takeIf { it > 0 } else null
        }

        /** Copia [input] → [output] hasta EOF o hasta que un lado falle (el otro extremo cerró); devuelve los bytes copiados. */
        fun pump(input: java.io.InputStream, output: java.io.OutputStream): Long {
            val buf = ByteArray(64 * 1024)
            var total = 0L
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n); output.flush()
                    total += n
                }
            } catch (_: java.io.IOException) { }
            return total
        }

        /** Puentes `relay` vivos a la vez (cada sesión grabando ocupa uno, fuera de [MAX_CLIENTS]). */
        const val MAX_RELAYS = 32

        /** Clientes atendidos a la vez; el que sobra recibe `err ocupado`. */
        const val MAX_CLIENTS = 8
        /** Plazo total para recibir un pedido entero (además del soTimeout de cada lectura). */
        const val REQUEST_DEADLINE_MS = 10_000L

        /** Toma un cupo; si no hay, responde `err ocupado` y devuelve false (el llamador cierra). */
        fun admit(slots: java.util.concurrent.Semaphore, out: java.io.OutputStream): Boolean {
            if (slots.tryAcquire()) return true
            runCatching { out.write("err ocupado\n".toByteArray()); out.flush() }
            return false
        }

        /** Lecturas que fallan (SocketTimeoutException) pasado [deadlineNanos] (System.nanoTime). */
        class DeadlineInputStream(input: java.io.InputStream, private val deadlineNanos: Long) : java.io.FilterInputStream(input) {
            private fun check() {
                if (System.nanoTime() - deadlineNanos > 0) throw java.net.SocketTimeoutException("plazo del pedido vencido")
            }
            override fun read(): Int { check(); return super.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int { check(); return super.read(b, off, len) }
        }

        /** Atiende un pedido ya admitido: lo lee con plazo total y escribe la respuesta (nada si vence o se corta). */
        /** [relay]: si devuelve true, se quedó con la conexión (puente `relay`) y aquí no se responde nada. */
        fun respond(input: java.io.InputStream, output: java.io.OutputStream, deadlineMs: Long, relay: ((String) -> Boolean)? = null, handle: (String, ByteArray?) -> String) {
            val (line, body) = try {
                readRequest(DeadlineInputStream(input, System.nanoTime() + deadlineMs * 1_000_000)) ?: return
            } catch (_: java.io.IOException) { return }
            if (relay != null && relay(line)) return
            output.write((handle(line, body) + "\n").toByteArray()); output.flush()
        }

        /**
         * Archivo regular de a lo sumo [max] bytes, sin seguir symlinks (O_NOFOLLOW) ni abrir FIFOs/dispositivos; lectura
         * acotada aunque crezca mientras se lee. Lanza IllegalArgumentException (mensaje en español) si no cumple.
         */
        fun readBoundedRegular(path: java.nio.file.Path, max: Int): ByteArray {
            val attrs = java.nio.file.Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            require(attrs.isRegularFile) { "no es un archivo regular (symlink, FIFO o carpeta): $path" }
            require(attrs.size() <= max) { "pasa de ${max / 1024} KiB: $path" }
            val opts = setOf(java.nio.file.StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            val bytes = java.nio.file.Files.newByteChannel(path, opts).use { ch ->
                val buf = java.nio.ByteBuffer.allocate(max + 1)
                while (buf.hasRemaining() && ch.read(buf) >= 0) { }
                buf.flip()
                ByteArray(buf.remaining()).also { buf.get(it) }
            }
            require(bytes.size <= max) { "pasa de ${max / 1024} KiB: $path" }
            return bytes
        }

        const val MAX_ALLOWLIST_BYTES = 64 * 1024

        /** files/enabled-apps.txt del Inspector (lo lee root): solo archivo regular, ≤ 64 KiB, UTF-8; si no, vacía. */
        fun readAllowlist(path: java.nio.file.Path): Set<String> = try {
            (decodeUtf8Strict(readBoundedRegular(path, MAX_ALLOWLIST_BYTES)) ?: "")
                .lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        } catch (_: Exception) { emptySet() }
        private val INACTIVE = Regex("inactivo: motivo=(\\S+)")

        /** La línea de /proc/net/unix termina en el nombre: "@inspector.12" no debe coincidir con "@inspector.123". */
        fun hasAgentSocket(procNetUnix: String, pid: Int): Boolean =
            Regex("@inspector\\.$pid$", RegexOption.MULTILINE).containsMatchIn(procNetUnix)

        /**
         * Limpia lo que dejó una ejecución anterior que murió a mitad de un `launch`: los wrap.<pkg> y los
         * `launch-*.cfg` de [scriptDir] (carpeta de root: nadie más puede plantar ahí). No depende de nada más del daemon.
         */
        fun cleanupStale(shell: Shell, registry: WrapRegistry, scriptDir: String = SCRIPT_DIR) {
            for (prop in registry.all().keys) clearWrap(shell, registry, prop)
            File(scriptDir).listFiles { f ->
                f.isFile && (
                    (f.name.startsWith("launch-") && f.name.endsWith(".cfg")) ||
                        STEALTH_TMP.matches(f.name) ||            // temporal efímero del camino sigiloso (a<nanos>)
                        STAGE_TMP.matches(f.name)                 // agente a medio copiar (libinspector.so.<nanos>.tmp)
                )
            }?.forEach { it.delete() }
            sweepOutputs(scriptDir)
        }

        private val OUTPUT_FILE = Regex("^(dump-.*[.]bin|cap-.*[.]pcap|hwbp-.*[.]ndjson)$")

        /** Borra volcados/capturas/watches de root con más de [maxAgeMs]: nadie más los limpia. */
        fun sweepOutputs(scriptDir: String = SCRIPT_DIR, maxAgeMs: Long = 30 * 60_000L) {
            val limit = System.currentTimeMillis() - maxAgeMs
            File(scriptDir).listFiles { f -> f.isFile && OUTPUT_FILE.matches(f.name) && f.lastModified() < limit }?.forEach { it.delete() }
        }

        private val STEALTH_TMP = Regex("^a\\d+$")
        private val STAGE_TMP = Regex("^libinspector\\.so\\..*\\.tmp$")

        /** Solo se olvida el paquete si setprop funcionó: si no, el próximo arranque lo vuelve a intentar. */
        private fun clearWrap(shell: Shell, registry: WrapRegistry, prop: String) {
            if (shell.run("setprop", prop, "").code == 0) registry.remove(prop)
        }

        /** Borra y crea con CREATE_NEW: no sigue symlinks plantados. Queda 644 (lo lee la app/el wrap) sin seguir enlaces. */
        fun writeNew(path: String, text: String) {
            val p = java.nio.file.Paths.get(path)
            java.nio.file.Files.deleteIfExists(p)
            java.nio.file.Files.newOutputStream(p, java.nio.file.StandardOpenOption.CREATE_NEW).use { it.write(text.toByteArray()) }
            java.nio.file.Files.getFileAttributeView(p, java.nio.file.attribute.PosixFileAttributeView::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ?.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))  // null en Windows (tests)
        }

        /** Una línea de a lo sumo max bytes; null si se excede o hay EOF sin datos. */
        fun readBoundedLine(input: java.io.InputStream, max: Int = 256): String? {
            val buf = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == '\n'.code) return buf.toString("UTF-8")
                if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
                if (buf.size() >= max) return null
                buf.write(b)
            }
        }

        /** Copia root-only del APK ya verificada (la crea service.sh). */
        const val TRUSTED_APK = "/data/adb/inspectord/inspector.apk"

        private fun extractAgent(): String = extractHelper("libinspector.so")

        /** Extrae lib/<abi>/<lib> (un helper nativo) de [TRUSTED_APK] a su carpeta root-only, +x. */
        private fun extractHelper(lib: String): String {
            val abi = RealShell.run("getprop", "ro.product.cpu.abi").out.trim()
            val dst = File(File(TRUSTED_APK).parentFile, lib)
            val tmp = File(dst.path + ".tmp")
            java.util.zip.ZipFile(TRUSTED_APK).use { z ->
                val e = z.getEntry("lib/" + (if (abi.startsWith("arm64")) "arm64-v8a" else "x86_64") + "/" + lib)
                    ?: error("la copia verificada no trae $lib")
                z.getInputStream(e).use { i -> tmp.outputStream().use { i.copyTo(it) } }
            }
            check(tmp.renameTo(dst)) { "no pude mover $lib" }
            dst.setReadable(true, false); dst.setExecutable(true, false)
            return dst.path
        }

        /** Lanza insp_hwbp. [outfile] "-" = síncrono (stdout); ruta = desatendido (fork). [stop] = freeze-on-hit (SIGSTOP). [bin] null = sin copia verificada. */
        private fun runHwbp(shell: Shell, bin: String?, pid: Int, addr: Long, type: String, count: Int, tmo: Int, len: Int, derefHex: String, ret: Boolean, follow: Boolean, outfile: String, stop: Boolean, filterHex: String = "-", chainHex: String = "-", stackDepth: Int = 0): String {
            if (bin == null) error("helper hwbp no disponible (daemon sin copia verificada)")
            return shell.run(bin, pid.toString(), java.lang.Long.toHexString(addr), type, count.toString(), tmo.toString(),
                len.toString(), derefHex, if (ret) "1" else "0", if (follow) "1" else "0", outfile, if (stop) "1" else "0", filterHex, chainHex, stackDepth.toString()).out
        }

        /** Arranca un hwbp desatendido a un archivo en SCRIPT_DIR; devuelve el token <childpid>:<basename>. */
        private fun runHwbpWatch(shell: Shell, bin: String?, pid: Int, addr: Long, type: String, count: Int, tmo: Int, len: Int, derefHex: String, ret: Boolean, follow: Boolean, stop: Boolean, filterHex: String = "-", chainHex: String = "-", stackDepth: Int = 0): String {
            val name = "hwbp-${System.nanoTime()}.ndjson"
            val out = runHwbp(shell, bin, pid, addr, type, count, tmo, len, derefHex, ret, follow, "$SCRIPT_DIR/$name", stop, filterHex, chainHex, stackDepth)
            val wpid = Regex("\"watch\":(\\d+)").find(out)?.groupValues?.get(1) ?: error("el watcher no arrancó: ${out.take(120)}")
            return "$wpid:$name"
        }

        /** Reanuda (SIGCONT) un proceso congelado por un hwbp-watch con stop=true. */
        private fun runHwbpResume(shell: Shell, pid: Int) { shell.run("kill", "-CONT", pid.toString()) }

        /** Lee el archivo NDJSON del watch (como root). Token ya validado por el handler. */
        private fun runHwbpPoll(token: String): String {
            val f = File("$SCRIPT_DIR/${token.substringAfter(':')}")
            return if (f.exists()) f.readText() else ""
        }

        /** Mata el watcher y borra su archivo. Token ya validado por el handler. */
        private fun runHwbpStop(shell: Shell, token: String) {
            val pid = token.substringBefore(':')
            // el pid pudo reciclarse tras terminar el watcher: solo se mata si sigue siendo el helper
            if (runCatching { File("/proc/$pid/cmdline").readText() }.getOrDefault("").contains("libinsp_hwbp")) shell.run("kill", pid)
            File("$SCRIPT_DIR/${token.substringAfter(':')}").delete()
        }

        /** Vuelca [len] bytes desde [addr] del pid a un .bin world-readable en SCRIPT_DIR; devuelve "<ruta> <bytes>". */
        private fun runPdump(shell: Shell, procMem: ProcMem, pid: Int, uid: Int, addr: Long, len: Long): String {
            val path = "$SCRIPT_DIR/dump-${System.nanoTime()}.bin"
            val res = File(path).outputStream().use { procMem.pdump(pid, uid, addr, len, it) }
            if (!res.startsWith("ok ")) { File(path).delete(); error(res) }
            shell.run("chmod", "644", path)  // que el CLI lo baje con `adb exec-out cat`
            return "$path ${res.substringAfter("ok ")}"
        }

        /** Captura a un .pcap world-readable en SCRIPT_DIR; devuelve "<ruta> <paquetes>". */
        private fun runPcap(shell: Shell, bin: String?, iface: String, port: Int, hostHex: String, seconds: Int, maxPkts: Int): String {
            if (bin == null) error("helper pcap no disponible (daemon sin copia verificada)")
            val path = "$SCRIPT_DIR/cap-${System.nanoTime()}.pcap"
            val out = shell.run(bin, iface, port.toString(), hostHex, seconds.toString(), maxPkts.toString(), path).out
            shell.run("chmod", "644", path)  // que el CLI lo baje con `adb exec-out cat` como shell
            val n = Regex("packets=(\\d+)").find(out)?.groupValues?.get(1) ?: "0"
            return "$path $n"
        }

        /** El estado root no puede vivir en un directorio controlado por shell: symlink fuera, dueño root, 0755. */
        private fun secureDir() {
            val d = File(SCRIPT_DIR)
            if (java.nio.file.Files.isSymbolicLink(d.toPath())) d.delete()
            d.mkdirs()
            RealShell.run("chown", "0:0", SCRIPT_DIR)
            RealShell.run("chmod", "755", SCRIPT_DIR)
            val owner = RealShell.run("stat", "-c", "%u %a", SCRIPT_DIR).out.trim()
            check(owner == "0 755") { "directorio inseguro: $owner" }
        }

        @JvmStatic
        fun main(args: Array<String>) {
            secureDir()
            val registry = WrapRegistry(File("$SCRIPT_DIR/wraps.txt"))
            cleanupStale(RealShell, registry)  // antes de todo lo que puede fallar (stat del uid, socket)
            val base = TrustSnapshot.read(RealShell)
            val uid = base.uid ?: error("no pude leer el uid de $DATA_DIR (¿Inspector instalado?)")
            // Agente de la copia verificada (service.sh nos ejecuta desde TRUSTED_APK); sin ella (arranque manual) usa el instalado.
            val agent = if (System.getenv("CLASSPATH") == TRUSTED_APK) extractAgent() else null
            val helper = if (System.getenv("CLASSPATH") == TRUSTED_APK) runCatching { extractHelper("libinsp_hwbp.so") }.getOrNull() else null
            val pcapBin = if (System.getenv("CLASSPATH") == TRUSTED_APK) runCatching { extractHelper("libinsp_pcap.so") }.getOrNull() else null
            // Si el Inspector se desinstaló/reinstaló/cambió de uid, cerrar: service.sh re-verifica y relanza.
            val trust = { if (!TrustSnapshot.read(RealShell).stillTrusted(base)) { System.err.println("Inspector cambió: cierro para re-verificar"); exitProcess(3) } }
            val allow = { readAllowlist(java.nio.file.Paths.get("$DATA_DIR/files/enabled-apps.txt")) }
            val procMem = ProcMem(RealProcFs)
            val d = InspectorDaemon(RealShell, registry, allow, uid, verifiedAgent = agent, procMem = procMem,
                hwbpExec = { pid, addr, type, count, tmo, len, derefHex, ret, stackDepth -> runHwbp(RealShell, helper, pid, addr, type, count, tmo, len, derefHex, ret, false, "-", false, "-", "-", stackDepth) },
                hwbpWatchExec = { pid, addr, type, count, tmo, len, derefHex, ret, follow, stop, filterHex, chainHex, stackDepth -> runHwbpWatch(RealShell, helper, pid, addr, type, count, tmo, len, derefHex, ret, follow, stop, filterHex, chainHex, stackDepth) },
                hwbpPollExec = { token -> runHwbpPoll(token) },
                hwbpStopExec = { token -> runHwbpStop(RealShell, token) },
                hwbpResumeExec = { pid -> runHwbpResume(RealShell, pid) },
                pcapExec = { iface, port, hostHex, seconds, maxPkts -> runPcap(RealShell, pcapBin, iface, port, hostHex, seconds, maxPkts) },
                pdumpExec = { pid, uid2, addr, len -> runPdump(RealShell, procMem, pid, uid2, addr, len) })
            // --hw (perf_event_open) baja paranoid bajo demanda (`perf on`); al salir se restaura, y si el daemon muere sin salir (SIGTERM/SIGKILL) lo restaura el siguiente con recoverPerf.
            d.recoverPerf()  // lo que dejó bajado un daemon anterior muerto con SIGTERM/SIGKILL
            Runtime.getRuntime().addShutdownHook(Thread { d.restorePerf() })
            thread(isDaemon = true) { while (true) { runCatching { d.sweep(); sweepOutputs() }.onFailure { System.err.println("sweep: $it") }; runCatching { Thread.sleep(5_000) } } }
            thread(isDaemon = true) { while (true) { runCatching { Thread.sleep(10_000) }; runCatching { trust() } } }
            val a11y = A11yKeeper(RealShell, File("$SCRIPT_DIR/a11y.state"))  // force-stop/reinstalar apaga la accesibilidad
            thread(isDaemon = true) { while (true) { runCatching { a11y.tick()?.let { System.err.println(it) } }; runCatching { Thread.sleep(3_000) } } }
            val server = LocalServerSocket("inspectord")
            val slots = java.util.concurrent.Semaphore(MAX_CLIENTS)
            val relays = java.util.concurrent.Semaphore(MAX_RELAYS)
            while (true) {
                // Un error de accept (o sin memoria) no mata el daemon: se reintenta.
                val s = try { server.accept() } catch (_: Throwable) { runCatching { Thread.sleep(100) }; continue }
                try {
                    // uid primero; trust() ya corre cada 10 s en su hilo (por conexión era un DoS sobre el hilo de accept)
                    val peer = s.peerCredentials.uid
                    if (peer != uid && peer != 0) { s.close(); continue }
                    if (!admit(slots, s.outputStream)) { s.close(); continue }
                    try {
                        s.soTimeout = 5000
                        thread {
                            var slotHeld = true
                            try {
                                val relay = { line: String ->
                                    val pid = relayPid(line)
                                    if (pid == null) false else {
                                        slots.release(); slotHeld = false  // el puente dura toda la sesión: no ocupa un cupo de pedido
                                        d.relay(pid, peer, s, relays)
                                        true
                                    }
                                }
                                respond(s.inputStream, s.outputStream, REQUEST_DEADLINE_MS, relay) { line, body -> d.handle(line, peer, body) }
                            } catch (_: Throwable) {
                            } finally { runCatching { s.close() }; if (slotHeld) slots.release() }
                        }
                    } catch (t: Throwable) { slots.release(); throw t }
                } catch (_: Throwable) { runCatching { s.close() } }
            }
        }
    }
}
