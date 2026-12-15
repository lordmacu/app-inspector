package com.lordmacu.inspector.daemon

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonLogicTest {
    class FakeShell(private val script: (List<String>) -> ShellResult = { ShellResult(0, "") }) : Shell {
        val cmds = mutableListOf<List<String>>()
        override fun run(vararg argv: String): ShellResult { cmds += argv.toList(); return script(argv.toList()) }
        fun setprops() = cmds.filter { it[0] == "setprop" }
    }

    private fun happy(argv: List<String>): ShellResult = when (argv[0]) {
        "pm" -> ShellResult(0, "package:/data/app/~~x/${argv[2]}-y/base.apk\n")
        "getprop" -> ShellResult(0, if (argv.getOrNull(1) == "ro.boot.qemu") "1\n" else "x86_64\n")  // emulador
        "cmd" -> ShellResult(0, "priority=0\ncom.x/.Main\n")
        "ls" -> ShellResult(0, "")  // dir de libs vacío por defecto (sin packer); los tests goLate lo sobreescriben
        else -> ShellResult(0, "")
    }

    /** pidof: la 1ra llamada (antes de force-stop) devuelve [before]; las siguientes, [after]. */
    private fun pidof(before: String, after: String): (List<String>) -> ShellResult? {
        var n = 0
        return { argv -> if (argv[0] == "pidof") ShellResult(0, if (n++ == 0) before else after) else null }
    }

    private fun registry() = WrapRegistry(File.createTempFile("wraps", ".txt").also { it.delete() })

    private fun daemon(shell: Shell, reg: WrapRegistry, allow: Set<String>) =
        InspectorDaemon(shell, reg, { allow }, 10213, agentWaitMs = 50, writeFile = { _, _ -> }, settleWaitMs = 2_000, settleMarginMs = 0)


    /** Una escritura que el kernel rechaza no es "ok" ni deja el original olvidado: perf on reintenta y perf off no borra perf.orig. */
    @Test fun perfWriteFailuresAreReportedAndKeepTheOriginal() {
        val dir = java.nio.file.Files.createTempDirectory("perf").toFile()
        var paranoid = "2"; var deny = true
        val d = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, scriptDir = dir.path,
            readPerf = { paranoid }, writePerf = { if (deny) false else { paranoid = it; true } })
        assertTrue(d.handle("perf on", 10213).startsWith("err"))
        assertFalse(File(dir, "perf.orig").exists())
        deny = false
        assertEquals("ok", d.handle("perf on", 10213)); assertEquals("-1", paranoid)  // reintenta: no quedó "ya bajado"
        deny = true
        d.restorePerf(); assertEquals("-1", paranoid)
        assertTrue(File(dir, "perf.orig").exists())   // el siguiente daemon todavía puede devolverlo
        deny = false
        d.restorePerf(); assertEquals("2", paranoid)
        assertFalse(File(dir, "perf.orig").exists())
    }

    private fun tmpDir() = java.nio.file.Files.createTempDirectory("perf").toFile().path

    @Test fun perfOnWithoutARecoveryRecordDoesNotTouchTheKernel() {
        val dir = java.io.File(tmpDir(), "no-existe")  // perf.orig no se puede escribir
        var paranoid = "2"
        val d = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, scriptDir = dir.path,
            readPerf = { paranoid }, writePerf = { paranoid = it; true })
        assertTrue(d.handle("perf on", 10213).startsWith("err"))
        assertEquals("2", paranoid)
    }

    @Test fun failedStartupRecoveryIsRetriedByPerfOff() {
        val dir = tmpDir()
        java.io.File(dir, "perf.orig").writeText("2")
        var paranoid = "-1"; var deny = true
        val d = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, scriptDir = dir,
            readPerf = { paranoid }, writePerf = { if (deny) false else { paranoid = it; true } })
        d.recoverPerf()
        assertTrue(d.handle("perf off", 10213).startsWith("err"))
        deny = false
        assertEquals("ok", d.handle("perf off", 10213)); assertEquals("2", paranoid)
        assertFalse(java.io.File(dir, "perf.orig").exists())
    }

    @Test fun perfOnRemembersOriginalAndOffRestoresIt() {
        var paranoid = "2"; val writes = mutableListOf<String>()
        val d = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, writeFile = { _, _ -> }, scriptDir = tmpDir(),
            readPerf = { paranoid }, writePerf = { paranoid = it; writes += it; true })
        assertEquals("2", paranoid)                       // arrancar el daemon no toca el kernel
        assertEquals("ok", d.handle("perf on", 10213))
        assertEquals("ok", d.handle("perf on", 10213))    // idempotente: no pisa el original con -1
        assertEquals("-1", paranoid)
        assertEquals("ok", d.handle("perf off", 10213))
        assertEquals("2", paranoid)
        assertEquals(listOf("-1", "2"), writes)
        assertEquals("ok", d.handle("perf off", 10213))   // sin nada que restaurar
        assertEquals(2, writes.size)
        assertEquals("err denied", d.handle("perf on", 99999))
    }

    @Test fun daemonKilledWithParanoidLoweredIsRestoredByTheNextOne() {
        // app_process no corre el shutdown hook con SIGTERM (pkill de start-daemon -Force) ni con SIGKILL: el original
        // queda en el directorio privado y el siguiente daemon lo devuelve al arrancar.
        val dir = java.nio.file.Files.createTempDirectory("perf").toFile()
        var paranoid = "2"
        val first = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, scriptDir = dir.path,
            readPerf = { paranoid }, writePerf = { paranoid = it; true })
        assertEquals("ok", first.handle("perf on", 10213))
        assertEquals("-1", paranoid)
        // muere sin restorePerf(); arranca otro
        val second = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, scriptDir = dir.path,
            readPerf = { paranoid }, writePerf = { paranoid = it; true })
        second.recoverPerf()
        assertEquals("2", paranoid)
        second.recoverPerf()                       // ya no queda nada guardado: no vuelve a escribir
        assertEquals("2", paranoid)
    }

    @Test fun restorePerfOnExitOnlyIfChanged() {
        var paranoid = "1"
        val d = InspectorDaemon(FakeShell(::happy), registry(), { emptySet() }, 10213, writeFile = { _, _ -> }, scriptDir = tmpDir(),
            readPerf = { paranoid }, writePerf = { paranoid = it; true })
        d.restorePerf(); assertEquals("1", paranoid)
        d.handle("perf on", 0); assertEquals("-1", paranoid)
        d.restorePerf(); assertEquals("1", paranoid)
    }

    @Test fun packageNames() {
        assertTrue(PackageGuard.isValidName("com.x.y"))
        assertFalse(PackageGuard.isValidName("com.x;rm -rf /"))
        assertFalse(PackageGuard.isValidName("x"))
        assertFalse(PackageGuard.isValidName("../a.b"))
    }

    @Test fun wrapScriptExact() {
        val s = WrapScript.build("/data/app/a/lib/x86_64/libinspector.so", AgentOptions(10213, "com.x", true))
        assertEquals(
            "#!/system/bin/sh\ncmd=\$1\nshift\n" +
                "exec \$cmd -Xplugin:libopenjdkjvmti.so '-agentpath:/data/app/a/lib/x86_64/libinspector.so=uid=10213;proc=com.x;trace=1' \"\$@\"\n",
            s,
        )
    }

    @Test fun notEnabledNoSetprop() {
        val sh = FakeShell(::happy)
        val r = daemon(sh, registry(), emptySet()).handle("launch com.x 1", 10213)
        assertEquals("err not-enabled", r)
        assertTrue(sh.setprops().isEmpty())
    }

    @Test fun amStartFailureClearsWrap() {
        val sh = FakeShell { if (it[0] == "am" && it[1] == "start") ShellResult(1, "boom") else happy(it) }
        val reg = registry()
        val r = daemon(sh, reg, setOf("com.x")).handle("launch com.x 1", 10213)
        assertTrue(r, r.startsWith("err"))
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
        assertTrue(reg.all().isEmpty())
    }

    @Test fun agentNoSocketReportsPidAndClears() {
        val p = pidof("", "4321\n")
        val sh = FakeShell { p(it) ?: happy(it) }
        val reg = registry()
        val r = daemon(sh, reg, setOf("com.x")).handle("launch com.x 0", 0)
        assertEquals("err agent-no-socket 4321", r)
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
        assertTrue(reg.all().isEmpty())
    }

    @Test fun agentTimeoutWithoutPid() {
        val sh = FakeShell { if (it[0] == "pidof") ShellResult(1, "") else happy(it) }
        assertEquals("err agent-timeout", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 0", 0))
    }

    @Test fun agentInactiveReasonFromLogcat() {
        val p = pidof("", "4321\n")
        val sh = FakeShell {
            p(it) ?: when (it[0]) {
                "logcat" -> {
                    assertEquals(listOf("logcat", "-d", "--pid=4321", "-s", "inspector:I"), it)
                    ShellResult(0, "12-01 I inspector: inactivo: motivo=cmdline cmdline=[x] proc=[com.x] uid=1\n")
                }
                else -> happy(it)
            }
        }
        assertEquals("err agent-inactive 4321 cmdline", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 0", 0))
    }

    @Test fun setpropFailureIsReportedAndClears() {
        val sh = FakeShell { if (it[0] == "setprop" && it[2].isNotEmpty()) ShellResult(1, "failed") else happy(it) }
        val reg = registry()
        assertEquals("err setprop", daemon(sh, reg, setOf("com.x")).handle("launch com.x 0", 0))
        assertTrue(sh.cmds.none { it[0] == "am" })
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
        assertTrue(reg.all().isEmpty())
    }

    @Test fun launchOk() {
        val p = pidof("", "77\n")
        val sh = FakeShell {
            p(it) ?: when (it[0]) {
                "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                else -> happy(it)
            }
        }
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun relaunchWaitsForNewPid() {
        // La app ya corría con 77; tras force-stop pidof aún la ve un instante: no vale, hay que esperar a 88.
        var n = 0
        val sh = FakeShell {
            when (it[0]) {
                "pidof" -> ShellResult(0, if (n++ < 2) "77\n" else "88\n")
                "cat" -> ShellResult(0, "0: 00 @inspector.77\n0: 00 @inspector.88\n")
                else -> happy(it)
            }
        }
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 5_000, writeFile = { _, _ -> })
        assertEquals("ok 88", d.handle("launch com.x 1", 10213))
    }

    private fun okShell(amStart: Int = 0): FakeShell {
        val p = pidof("", "77\n")
        return FakeShell {
            p(it) ?: when {
                it[0] == "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                it[0] == "am" && it[1] == "start" -> ShellResult(amStart, "")
                else -> happy(it)
            }
        }
    }

    @Test fun launchWritesCfgFromRequestAndPassesOption() {
        val sh = okShell()
        val files = LinkedHashMap<String, String>()
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s",
            writeFile = { p, t -> files[p] = t })
        val cfg = "allow call\nhook La/B;|m|()V|screen|x||\ninc com.x.\n"  // `allow call`: el daemon trata el cuerpo como opaco; el agente cuenta las líneas desconocidas (badLines) sin fallar
        val body = cfg.toByteArray()
        assertEquals("ok 77", d.handle(DaemonClient.launchLine("com.x", true, emptyList(), 1, body.size), 10213, body))
        val path = files.keys.single { it.endsWith(".cfg") }
        assertTrue(path, Regex("^/s/launch-com\\.x\\.\\d+\\.cfg$").matches(path))
        assertEquals(cfg, files[path])
        assertTrue(sh.cmds.contains(listOf("chmod", "644", path)))
        assertTrue(files["/s/wrap-com.x-0.sh"]!!, files["/s/wrap-com.x-0.sh"]!!.contains("=uid=10213;proc=com.x;trace=1;cfg=$path'"))
        assertTrue(sh.cmds.indexOf(listOf("rm", "-f", path)) > sh.cmds.indexOfFirst { it[0] == "am" && it[1] == "start" })
        // nada de las carpetas del Inspector ni copias/movidas/borrados recursivos como root
        assertTrue(sh.cmds.toString(), sh.cmds.none { c -> c.any { it.contains(InspectorDaemon.DATA_DIR) } })
        assertTrue(sh.cmds.none { it[0] == "mv" && it.last().endsWith(".cfg") || it[0] == "cp" && it.last().endsWith(".cfg") })
        assertTrue(sh.cmds.none { it[0] == "rm" && it.any { a -> a.startsWith("-") && 'r' in a } })
        // dos lanzamientos: nombres distintos
        d.handle(DaemonClient.launchLine("com.x", true, emptyList(), 1, body.size), 10213, body)
        assertEquals(2, files.keys.count { it.endsWith(".cfg") })
    }

    @Test fun cfgDeletedEvenIfAmStartFails() {
        val sh = okShell(amStart = 1)
        val files = LinkedHashMap<String, String>()
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s", writeFile = { p, t -> files[p] = t })
        val body = "hook x\n".toByteArray()
        assertTrue(d.handle("launch com.x 1 cfg=${body.size}", 10213, body).startsWith("err am-start"))
        val path = files.keys.single { it.endsWith(".cfg") }
        assertTrue(sh.cmds.contains(listOf("rm", "-f", path)))
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
    }

    @Test fun badCfgRejectedBeforeAnyShell() {
        val sh = okShell()
        val d = daemon(sh, registry(), setOf("com.x"))
        val big = ByteArray(InspectorDaemon.MAX_CFG_BYTES + 1) { 'a'.code.toByte() }
        assertEquals("err bad-cfg", d.handle("launch com.x 1 cfg=${big.size}", 10213, big)) // pasa de 256 KiB
        assertEquals("err bad-cfg", d.handle("launch com.x 1 cfg=2", 10213, byteArrayOf(0xC3.toByte(), 0x28))) // UTF-8 inválido
        assertEquals("err bad-cfg", d.handle("launch com.x 1 cfg=5", 10213, null)) // falta el cuerpo
        assertEquals("err bad-cfg", d.handle("launch com.x 1 cfg=5", 10213, "abc".toByteArray())) // cuerpo corto
        assertEquals("err bad-cfg", d.handle("launch com.x 1 cfg=0", 10213, ByteArray(0)))
        assertEquals("err bad-cfg", d.handle("launch com.x 1 cfg=x", 10213, null))
        assertTrue(sh.cmds.isEmpty())
        // exactamente 256 KiB sí vale
        val max = ByteArray(InspectorDaemon.MAX_CFG_BYTES) { 'a'.code.toByte() }
        assertEquals("ok 77", daemon(okShell(), registry(), setOf("com.x")).handle("launch com.x 1 cfg=${max.size}", 10213, max))
    }

    @Test fun readRequestReadsCfgBodyFromSocket() {
        fun req(bytes: ByteArray) = InspectorDaemon.readRequest(bytes.inputStream())
        val body = "hook ñ\n".toByteArray()
        val ok = req("launch com.x 0 exc=2 cfg=${body.size} a.\n".toByteArray() + body)!!
        assertEquals("launch com.x 0 exc=2 cfg=${body.size} a.", ok.first)
        assertTrue(ok.second!!.contentEquals(body))
        assertEquals(null, req("launch com.x 0 cfg=10\nabc".toByteArray())!!.second) // el cliente cortó antes
        val over = req("launch com.x 0 cfg=${InspectorDaemon.MAX_CFG_BYTES + 1}\nxyz".toByteArray())!!
        assertEquals(null, over.second) // fuera de rango: no se lee nada
        assertEquals("status", req("status\n".toByteArray())!!.first)
        assertEquals(null, InspectorDaemon.cfgLength("status cfg=3"))
        assertEquals(12, InspectorDaemon.cfgLength("launch com.x 1 cfg=12 a."))
        assertEquals(null, InspectorDaemon.cfgLength("launch com.x 1 a. cfg=12")) // solo tras trace/exc
        // main=1 (traza del hilo UI) va entre exc= y procs=: antes cfgLength no lo saltaba y el launch daba bad-cfg
        assertEquals(7, InspectorDaemon.cfgLength("launch com.x 1 exc=2 main=1 procs=com.x:a nativetls=1 webviewdbg=1 cfg=7 p."))
        assertTrue(AgentOptions(1, "p", true, webviewDbg = true).encode().contains(";webviewdbg=1"))
        assertFalse(AgentOptions(1, "p", true).encode().contains("webviewdbg"))
        assertTrue(DaemonClient.launchLine("com.x", true, emptyList(), 1, webviewDbg = true).split(" ").contains("webviewdbg=1"))
        assertFalse(DaemonClient.launchLine("com.x", true, emptyList(), 1).contains("webviewdbg"))
        assertEquals(7, InspectorDaemon.cfgLength(DaemonClient.launchLine("com.x", true, listOf("p."), 0, cfgBytes = 7, traceMain = true)))
        // late=1: va tras memcap= y antes de cfg=; cfgLength DEBE saltarlo y seguir hallando cfg= (si no, cfg se pierde en silencio)
        assertTrue(DaemonClient.launchLine("com.x", false, emptyList(), AgentOptions.DEFAULT_EXC, cfgBytes = 42, nativeTls = true, memCap = "libx.so", late = true).let { Regex("memcap=libx\\.so late=1 cfg=42").containsMatchIn(it) })
        assertFalse(DaemonClient.launchLine("com.x", true, emptyList(), 1).contains("late="))
        assertEquals(42, InspectorDaemon.cfgLength(DaemonClient.launchLine("com.x", false, emptyList(), AgentOptions.DEFAULT_EXC, cfgBytes = 42, memCap = "libx.so", late = true)))
    }

    @Test fun ctlReadsLocalCfgWithoutFollowingLinks() {
        val dir = java.nio.file.Files.createTempDirectory("cfg")
        val f = dir.resolve("a.cfg")
        java.nio.file.Files.write(f, "hook x\n".toByteArray())
        assertEquals("hook x\n", InspectorCtl.readLocalCfg(f))
        val big = dir.resolve("big.cfg")
        java.nio.file.Files.write(big, ByteArray(InspectorDaemon.MAX_CFG_BYTES + 1) { 'a'.code.toByte() })
        assertTrue(runCatching { InspectorCtl.readLocalCfg(big) }.exceptionOrNull()!!.message!!.contains("pasa de 256 KiB"))
        val bad = dir.resolve("bad.cfg")
        java.nio.file.Files.write(bad, byteArrayOf(0xFF.toByte()))
        assertTrue(runCatching { InspectorCtl.readLocalCfg(bad) }.exceptionOrNull()!!.message!!.contains("UTF-8"))
        assertTrue(runCatching { InspectorCtl.readLocalCfg(dir) }.exceptionOrNull()!!.message!!.contains("archivo regular"))
        val link = dir.resolve("link.cfg")
        try { java.nio.file.Files.createSymbolicLink(link, f) } catch (e: Exception) { return } // sin permiso de symlinks (Windows)
        assertTrue(runCatching { InspectorCtl.readLocalCfg(link) }.exceptionOrNull()!!.message!!.contains("archivo regular"))
    }

    @Test fun busyDaemonRejectsBeyondMaxClients() {
        val slots = java.util.concurrent.Semaphore(InspectorDaemon.MAX_CLIENTS)
        repeat(InspectorDaemon.MAX_CLIENTS) { assertTrue(InspectorDaemon.admit(slots, java.io.ByteArrayOutputStream())) }
        val out = java.io.ByteArrayOutputStream()
        assertFalse(InspectorDaemon.admit(slots, out))
        assertEquals("err ocupado\n", out.toString())
        slots.release()
        assertTrue(InspectorDaemon.admit(slots, java.io.ByteArrayOutputStream()))
    }

    @Test fun respondReadsChunkedBodyAndHonoursDeadline() {
        val body = "hook ñ\n".repeat(3000).toByteArray()
        // stream que entrega de a pocos bytes (como un socket)
        class Trickle(b: ByteArray) : java.io.InputStream() {
            val src = b.inputStream()
            override fun read() = src.read()
            override fun read(b: ByteArray, off: Int, len: Int) = src.read(b, off, minOf(len, 7))
        }
        var got: ByteArray? = null
        val out = java.io.ByteArrayOutputStream()
        InspectorDaemon.respond(Trickle("launch com.x 0 cfg=${body.size}\n".toByteArray() + body), out, 10_000) { _, b -> got = b; "ok 1" }
        assertTrue(got!!.contentEquals(body))
        assertEquals("ok 1\n", out.toString())
        // plazo vencido: no se atiende ni se responde
        val late = java.io.ByteArrayOutputStream()
        var called = false
        InspectorDaemon.respond("status\n".toByteArray().inputStream(), late, -1) { _, _ -> called = true; "ok" }
        assertFalse(called)
        assertEquals(0, late.size())
    }

    @Test fun cleanupStaleRemovesLeftoverLaunchCfgs() {
        val dir = java.nio.file.Files.createTempDirectory("insp").toFile()
        val stale = listOf(
            File(dir, "launch-com.x.123.cfg"),       // cfg huérfano
            File(dir, "a123456789"),                 // temporal del camino sigiloso
            File(dir, "libinspector.so.999.tmp"),    // agente a medio copiar (stageAgent)
        ).onEach { it.writeText("x") }
        val keep = listOf(File(dir, "wrap-com.x.sh"), File(dir, "libinspector.so"), File(dir, "launch-notes.txt"), File(dir, "ab.txt"))
        keep.forEach { it.writeText("x") }
        InspectorDaemon.cleanupStale(FakeShell(), registry(), dir.path)
        assertTrue(stale.none { it.exists() })
        assertTrue(keep.all { it.exists() })
    }

    @Test fun allowlistReadWithoutFollowingLinksAndBounded() {
        val dir = java.nio.file.Files.createTempDirectory("allow")
        val f = dir.resolve("enabled-apps.txt")
        java.nio.file.Files.write(f, " com.a \n\ncom.b\n".toByteArray())
        assertEquals(setOf("com.a", "com.b"), InspectorDaemon.readAllowlist(f))
        assertEquals(emptySet<String>(), InspectorDaemon.readAllowlist(dir.resolve("no-existe.txt")))
        assertEquals(emptySet<String>(), InspectorDaemon.readAllowlist(dir)) // carpeta
        val big = dir.resolve("big.txt")
        java.nio.file.Files.write(big, ByteArray(InspectorDaemon.MAX_ALLOWLIST_BYTES + 1) { 'a'.code.toByte() })
        assertEquals(emptySet<String>(), InspectorDaemon.readAllowlist(big))
        val link = dir.resolve("link.txt")
        try { java.nio.file.Files.createSymbolicLink(link, f) } catch (e: Exception) { return } // sin permiso de symlinks (Windows)
        assertEquals(emptySet<String>(), InspectorDaemon.readAllowlist(link))
    }

    @Test fun hookBatchesRespectLineAndFrameCaps() {
        val warn = mutableListOf<String>()
        val many = (1..130).map { "La/B;|m$it|()V|screen|x||" }
        assertEquals(listOf(64, 64, 2), InspectorCtl.hookBatches(many, { warn += it }).map { it.size })
        val big = "x".repeat(30_000)
        val b = InspectorCtl.hookBatches(listOf(big, big, big, "y".repeat(70_000)), { warn += it })
        assertEquals(listOf(2, 1), b.map { it.size }) // 2 × 30 KB entran en una trama de 64 KiB, el tercero no
        assertEquals(1, warn.size)
        assertTrue(warn[0], warn[0].startsWith("[aviso] gancho omitido"))
        for (x in b) com.lordmacu.inspector.wire.Commands.hooksAdd(1, x) // no lanza
    }

    @Test fun encodesCfgAfterInc() {
        assertEquals(
            "uid=1;proc=a.b;trace=0;exc=2;inc=a.;cfg=/data/local/tmp/inspectord/launch-a.b.cfg",
            AgentOptions(1, "a.b", false, listOf("a."), 2, "/data/local/tmp/inspectord/launch-a.b.cfg").encode(),
        )
        assertEquals("uid=1;proc=a.b;trace=1;cfg=/x.cfg", AgentOptions(1, "a.b", true, cfg = "/x.cfg").encode())
    }

    @Test fun daemonClientParsesPidBeforeExtraWords() {
        assertEquals(77, DaemonClient.parsePid("ok 77 cfg-ignored").getOrThrow())
        assertEquals(77, DaemonClient.parsePid("ok 77").getOrThrow())
        assertEquals(listOf(7 to "com.x", 8 to "com.x:catalog"), DaemonClient.parseAgents("7:com.x,8:com.x:catalog"))
        assertEquals(emptyList<Pair<Int, String>>(), DaemonClient.parseAgents(""))
        // app-launch (la ruta que graba) → línea launch del socket
        assertEquals("launch com.x 1 0 memcap=libr.so procs=com.x:a,com.x:b webviewdbg=1",
            InspectorCtl.appLaunchLine(arrayOf("app-launch", "com.x", "--trace", "--procs", "com.x:a,com.x:b", "--webview-dbg", "--memcap", "libr.so")))
        assertEquals("launch com.x 0 1 nativetls=1 late=1", InspectorCtl.appLaunchLine(arrayOf("app-launch", "com.x", "--main", "--native-tls", "--late")))
        assertEquals(null, InspectorCtl.appLaunchLine(arrayOf("app-launch", "com.x", "--procs", "--trace")))  // --procs sin valor no se come el flag
        assertEquals(null, InspectorCtl.appLaunchLine(arrayOf("app-launch", "com.x", "--bogus")))
        assertTrue(DaemonClient.parsePid("err agent-timeout").isFailure)
    }

    @Test fun socketNameMatchesWholePid() {
        assertTrue(InspectorDaemon.hasAgentSocket("a\n0: 00 01 @inspector.12\nb", 12))
        assertFalse(InspectorDaemon.hasAgentSocket("0: 00 01 @inspector.123\n", 12))
        assertFalse(InspectorDaemon.hasAgentSocket("0: 00 01 @inspector.12.x\n", 12))
    }

    @Test fun cleanupKeepsPackageWhenSetpropFails() {
        val reg = registry().also { it.add("wrap.com.a", null); it.add("wrap.com.b", null) }
        val sh = FakeShell { if (it[0] == "setprop" && it[1] == "wrap.com.a") ShellResult(1, "") else ShellResult(0, "") }
        daemon(sh, reg, emptySet()).cleanupStale()
        assertEquals(setOf("wrap.com.a"), reg.all().keys)  // se reintenta en el próximo arranque
    }

    @Test fun agentStagedToPathWithoutEquals() {
        val p = pidof("", "77\n")
        val sh = FakeShell {
            p(it) ?: when (it[0]) {
                "pm" -> ShellResult(0, "package:/data/app/~~ab==/com.lordmacu.inspector-cd==/base.apk\n")
                "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                else -> happy(it)
            }
        }
        var script = ""
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s",
            writeFile = { _, t -> script = t })
        assertEquals("ok 77", d.handle("launch com.x 1", 10213))
        val cp = sh.cmds.single { it[0] == "cp" }
        assertEquals("/data/app/~~ab==/com.lordmacu.inspector-cd==/lib/x86_64/libinspector.so", cp[1])
        assertTrue(cp[2], cp[2].startsWith("/s/libinspector.so.") && cp[2].endsWith(".tmp"))
        assertTrue(sh.cmds.contains(listOf("mv", "-f", cp[2], "/s/libinspector.so")))
        assertTrue(script, script.contains("'-agentpath:/s/libinspector.so=uid=10213;proc=com.x;trace=1'"))
        val failing = FakeShell { if (it[0] == "cp") ShellResult(1, "no") else happy(it) }
        assertEquals("err no-agent-path", daemon(failing, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun launchWithIncludeGoesToAgentOptions() {
        val p = pidof("", "77\n")
        val sh = FakeShell {
            p(it) ?: when (it[0]) {
                "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                else -> happy(it)
            }
        }
        var script = ""
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, writeFile = { _, t -> script = t })
        assertEquals("ok 77", d.handle("launch com.x 1 com.x. \$Proxy", 10213))
        assertTrue(script, script.contains("=uid=10213;proc=com.x;trace=1;inc=com.x.,\$Proxy'"))
    }

    @Test fun excOptionTravelsFromClientLineToWrapScript() {
        assertEquals("launch com.x 1", DaemonClient.launchLine("com.x", true, emptyList(), 1))
        assertEquals("launch com.x 0 exc=2 a. b.", DaemonClient.launchLine("com.x", false, listOf("a.", "b."), 2))
        assertEquals("uid=1;proc=a.b;trace=0;exc=2", AgentOptions(1, "a.b", false, exc = 2).encode())
        assertEquals("uid=1;proc=a.b;trace=1;main=1", AgentOptions(1, "a.b", true, traceMain = true).encode())
        assertEquals("launch com.x 1 main=1", DaemonClient.launchLine("com.x", true, emptyList(), 1, traceMain = true))
        assertEquals("uid=1;proc=a.b;trace=1;exc=0;inc=a.", AgentOptions(1, "a.b", true, listOf("a."), 0).encode())
        val p = pidof("", "77\n")
        val sh = FakeShell { p(it) ?: if (it[0] == "cat") ShellResult(0, "0: 00 @inspector.77\n") else happy(it) }
        var script = ""
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, writeFile = { _, t -> script = t })
        assertEquals("ok 77", d.handle("launch com.x 0 exc=2 com.x.", 10213))
        assertTrue(script, script.contains("=uid=10213;proc=com.x;trace=0;exc=2;inc=com.x.'"))
        assertEquals("err bad-exc", d.handle("launch com.x 0 exc=3", 10213))
        assertEquals("err bad-exc", d.handle("launch com.x 0 exc=x", 10213))
    }

    @Test fun dumpNetPrintsDecodedHttp() {
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) {}
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(2, 1, "p", false))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(1, "net", "tls.write"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(2, "net", "tls.read"))
                yield(com.lordmacu.inspector.wire.AgentMessage.Hook(1, 1, 1, 0, 3,
                    listOf(com.lordmacu.inspector.wire.WireValue.Bytes("GET /a HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray(), false, 28))))
                yield(com.lordmacu.inspector.wire.AgentMessage.Hook(2, 1, 2, 1, 3,
                    listOf(com.lordmacu.inspector.wire.WireValue.Bytes("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(), false, 38))))
            }
            override fun close() {}
        }
        val out = mutableListOf<String>()
        InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, net = true)
        assertEquals(out.toString(), 1, out.size)
        assertTrue(out[0], out[0].startsWith("[red] GET https://h/a → 200 "))
    }

    @Test fun dumpNetPrintsDropWarningOnceAtTheEnd() {
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) {}
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(2, 1, "p", false))
                yield(com.lordmacu.inspector.wire.AgentMessage.Dropped(3, 1, 2))
                yield(com.lordmacu.inspector.wire.AgentMessage.Dropped(5, 1, 4))
            }
            override fun close() {}
        }
        val out = mutableListOf<String>()
        InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, net = true)
        assertEquals(1, out.size)
        assertTrue(out[0], out[0].startsWith("[aviso]") && out[0].contains("5"))
        assertTrue(AgentOptions.validExc(2) && !AgentOptions.validExc(3) && !AgentOptions.validExc(-1))
    }

    @Test fun dumpNetAndPrettyWarnUnavailableHookOncePerDef() {
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) {}
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(2, 1, "p", false))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(1, "net", "(no disponible) tls.write"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(1, "net", "(no disponible) tls.write"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(2, "exception", "(no disponible) exception.catch"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(3, "net", "tls.read"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(4, "exception", "(desactivado) exception.catch"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(4, "exception", "(desactivado) exception.catch"))
            }
            override fun close() {}
        }
        for (mode in listOf("net", "pretty")) {
            val out = mutableListOf<String>()
            InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, net = mode == "net", pretty = mode == "pretty")
            assertEquals(
                mode,
                listOf("[aviso] gancho no disponible: tls.write", "[aviso] gancho no disponible: exception.catch", "[info] gancho desactivado por opción: exception.catch"),
                out,
            )
        }
    }

    @Test fun parseExcValidatesCliValue() {
        assertEquals(2, AgentOptions.parseExc("2"))
        assertEquals(0, AgentOptions.parseExc("0"))
        assertEquals(null, AgentOptions.parseExc("3"))
        assertEquals(null, AgentOptions.parseExc("x"))
        assertEquals(null, AgentOptions.parseExc(null))
    }

    @Test fun badIncludeRejectedBeforeAnyShell() {
        val sh = FakeShell(::happy)
        val d = daemon(sh, registry(), setOf("com.x"))
        assertEquals("err bad-include", d.handle("launch com.x 1 com.x';rm", 10213))
        assertEquals("err bad-include", d.handle("launch com.x 1 a,b", 10213))
        assertEquals("err bad-include", d.handle("launch com.x 1 " + (1..33).joinToString(" ") { "p$it." }, 10213))
        assertTrue(sh.cmds.isEmpty())
        assertEquals("uid=1;proc=a.b;trace=0", AgentOptions(1, "a.b", false).encode())
        assertEquals("uid=1;proc=a.b;trace=1;inc=a.,b.", AgentOptions(1, "a.b", true, listOf("a.", "b.")).encode())
    }

    @Test fun cleanupStale() {
        val reg = registry().also { it.add("wrap.com.a", null); it.add("wrap.com.b", null) }
        val sh = FakeShell()
        daemon(sh, reg, emptySet()).cleanupStale()
        assertTrue(sh.setprops().contains(listOf("setprop", "wrap.com.a", "")))
        assertTrue(sh.setprops().contains(listOf("setprop", "wrap.com.b", "")))
        assertTrue(reg.all().isEmpty())
    }

    @Test fun deniedPeer() {
        assertEquals("err denied", daemon(FakeShell(), registry(), emptySet()).handle("status", 10999))
    }

    @Test fun boundedLine() {
        fun rd(t: String, max: Int = 8) = InspectorDaemon.readBoundedLine(t.toByteArray().inputStream(), max)
        assertEquals("status", rd("status\nmas"))
        assertEquals(null, rd("a".repeat(100)))
        assertEquals(null, rd(""))
    }

    @Test fun registryIgnoresInvalidEntries() {
        val f = File.createTempFile("wraps", ".txt")
        f.writeText("com.a\n../evil\n; rm -rf /\n")
        assertEquals(setOf("wrap.com.a"), WrapRegistry(f).all().keys)
        val sh = FakeShell()
        daemon(sh, WrapRegistry(f), emptySet()).cleanupStale()
        assertEquals(1, sh.setprops().size)
    }

    @Test fun writeNewReplacesSymlinkWithoutFollowing() {
        val dir = java.nio.file.Files.createTempDirectory("wn").toFile()
        val target = File(dir, "target").also { it.writeText("keep") }
        val link = File(dir, "wrap.sh")
        try { java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath()) } catch (e: Exception) { return }
        InspectorDaemon.writeNew(link.path, "new")
        assertEquals("keep", target.readText())
        assertEquals("new", link.readText())
    }

    @Test fun limitsDependOnAgentVersion() {
        assertEquals(4 + 1 + 8, InspectorCtl.limitsFor(2, 256).size)
        assertEquals(4 + 1 + 4, InspectorCtl.limitsFor(1, 256).size)
    }

    private class SilentSource : com.lordmacu.inspector.agent.AgentSource {
        val closed = java.util.concurrent.CountDownLatch(1)
        val sent = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        override fun send(frame: ByteArray) { sent += frame }
        override fun messages(): Sequence<com.lordmacu.inspector.wire.AgentMessage> = sequence {
            closed.await()  // bloquea hasta close(), como un socket mudo
        }
        override fun close() = closed.countDown()
    }

    @Test fun dumpWithoutHelloEndsWithSpanishError() {
        val src = SilentSource()
        val t0 = System.nanoTime()
        val e = try {
            InspectorCtl.runDump(src, 60_000, 150, emptyList(), null, {}); null
        } catch (e: InspectorCtl.DumpException) { e }
        assertTrue(e != null)
        assertTrue(e!!.message!!, e.message!!.contains("no respondió"))
        assertTrue(e.message!!, e.message!!.contains("un solo cliente") && e.message!!.contains("burbuja"))
        if (com.lordmacu.inspector.PerfGate.on) assertTrue("tardó demasiado", (System.nanoTime() - t0) / 1_000_000 < 5_000)
        assertTrue(src.sent.isEmpty())
    }

    @Test fun dumpRejectsNewerProtocolWithSpanishError() {
        val sent = mutableListOf<ByteArray>()
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) { sent += frame }
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(com.lordmacu.inspector.wire.AgentMessage.PROTOCOL_VERSION + 1, 1, "p", false))
            }
            override fun close() {}
        }
        val e = try { InspectorCtl.runDump(src, 50, 1_000, emptyList(), 256, {}); null } catch (e: InspectorCtl.DumpException) { e }
        assertTrue(e != null && e.message!!.contains("protocolo v${com.lordmacu.inspector.wire.AgentMessage.PROTOCOL_VERSION + 1}") && e.message!!.contains("solo entiende hasta"))
        assertTrue(sent.isEmpty()) // nada de comandos a un agente que no entendemos
    }

    @Test fun dumpWithHelloSendsLimitsByVersionAndPrintsHooks() {
        for (v in 1..2) {
            val closed = java.util.concurrent.CountDownLatch(1)
            val sent = mutableListOf<ByteArray>()
            val src = object : com.lordmacu.inspector.agent.AgentSource {
                override fun send(frame: ByteArray) { sent += frame }
                override fun messages() = sequence {
                    yield(com.lordmacu.inspector.wire.AgentMessage.Hello(v, 1, "p", false))
                    yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(1, "net", "tls.read"))
                    yield(com.lordmacu.inspector.wire.AgentMessage.Hook(1, 1, 1, 1, 3, emptyList()))
                }
                override fun close() = closed.countDown()
            }
            val out = mutableListOf<String>()
            InspectorCtl.runDump(src, 50, 1_000, emptyList(), 256, { out += it })
            assertEquals(listOf("HOOK_DEF 1 [net] tls.read", "HOOK <- tls.read [1] obj=3 "), out)
            assertEquals(if (v >= 2) 13 else 9, sent[1].size)
            assertEquals(3, sent.size) // filtros, límites, start
            val pretty = mutableListOf<String>()
            InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { pretty += it }, trace = false, pretty = true)
            assertEquals(listOf("[net] tls.read #3"), pretty)
        }
    }

    @Test fun dumpHooksFileSendsHooksAddAfterFiltersAndPrintsStates() {
        val sent = mutableListOf<ByteArray>()
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) { sent += frame }
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(3, 1, "p", false))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(0x4000, "screen", "x"))
                yield(com.lordmacu.inspector.wire.AgentMessage.HooksResult(1, 0, listOf(
                    com.lordmacu.inspector.wire.HookAddResult(0x4000, 1), com.lordmacu.inspector.wire.HookAddResult(0x4001, 2),
                    com.lordmacu.inspector.wire.HookAddResult(0xFFFF, 3))))
            }
            override fun close() {}
        }
        val lines = listOf("La/B;|m|()V|screen|x||", "La/B;|n|()V|screen|y||", "mal")
        val out = mutableListOf<String>()
        InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, pretty = true, hooks = lines)
        assertEquals(listOf("[hooks] req=1 estados=1,2,3", "[aviso] gancho pendiente: x"), out)
        assertEquals(0x83, sent[0][4].toInt() and 0xFF) // filtros primero
        assertTrue(sent[1].contentEquals(com.lordmacu.inspector.wire.Commands.hooksAdd(1, lines)))
        assertEquals(2, sent.size)
    }

    @Test fun dumpHooksFileWithOldAgentSaysSo() {
        val sent = mutableListOf<ByteArray>()
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) { sent += frame }
            override fun messages() = sequence { yield(com.lordmacu.inspector.wire.AgentMessage.Hello(2, 1, "p", false)) }
            override fun close() {}
        }
        val out = mutableListOf<String>()
        InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, pretty = true, hooks = listOf("x"))
        assertEquals(listOf("[hooks] agente v2: sin HOOKS_ADD"), out)
        assertEquals(1, sent.size) // solo filtros
    }

    @Test fun dumpPrettyDeobfuscatesObjectClasses() {
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) {}
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(3, 1, "p", false))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(0x4000, "screen", "fragment.resume"))
                yield(com.lordmacu.inspector.wire.AgentMessage.Hook(1, 1, 0x4000, 0, 0, listOf(
                    com.lordmacu.inspector.wire.WireValue.Obj("La/b;", 0xab), com.lordmacu.inspector.wire.WireValue.Str("lista", false))))
            }
            override fun close() {}
        }
        val out = mutableListOf<String>()
        InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, pretty = true,
            classNames = { if (it == "La/b;") "Lcom/x/ListaFragment;" else it })
        assertEquals(listOf("[screen] fragment.resume ListaFragment@ab \"lista\""), out)
    }

    @Test fun planWritesCfgWithHookLines() {
        val text = InspectorCtl.cfgText("com.x", listOf("La/B;|m|()V|screen|x||"), listOf("y: inlineado"))
        val c = text.lines().filter { it.isNotEmpty() && !it.startsWith("#") }
        assertEquals(listOf("hook La/B;|m|()V|screen|x||"), c)
        assertTrue(text, text.contains("# omitido: y: inlineado"))
    }

    @Test fun dumpBytesPrintsWholePayloadEscapedAndDropped() {
        val src = object : com.lordmacu.inspector.agent.AgentSource {
            override fun send(frame: ByteArray) {}
            override fun messages() = sequence {
                yield(com.lordmacu.inspector.wire.AgentMessage.Hello(2, 1, "p", false))
                yield(com.lordmacu.inspector.wire.AgentMessage.HookDef(1, "net", "tls.write"))
                val data = "GET /\r\n\"a\\b\u0001".toByteArray(Charsets.ISO_8859_1)
                yield(com.lordmacu.inspector.wire.AgentMessage.Hook(1, 1, 1, 0, 3,
                    listOf(com.lordmacu.inspector.wire.WireValue.Bytes(data, true, 1048576))))
                yield(com.lordmacu.inspector.wire.AgentMessage.Dropped(5, 1, 4))
            }
            override fun close() {}
        }
        val out = mutableListOf<String>()
        InspectorCtl.runDump(src, 50, 1_000, emptyList(), null, { out += it }, trace = false, bytes = true)
        assertEquals(
            listOf(
                "HOOK_DEF 1 [net] tls.write",
                "HOOK -> tls.write [1] obj=3 bytes[1048576] n=12 trunc=1 \"GET /\\r\\n\\\"a\\\\b\\x01\"",
                "DROPPED total=5 trace=1 hooks=4",
            ),
            out,
        )
    }

    // --- Fase 8 Task 8: selección de estrategia y camino sigiloso para teléfonos reales ---

    /**
     * Teléfono real: no qemu/ranchu. [debuggable] = `getprop ro.debuggable`; [dumpsysAbi] = `primaryCpuAbi`.
     * `pidof`: las 2 primeras llamadas (chequeo de proceso vivo y `previous`) vacías → sin force-stop y previous vacío;
     * luego devuelve el pid nuevo 77. [over] intercepta comandos puntuales (fallos de attach/cp) antes del resto.
     */
    private fun physical(debuggable: String = "0", dumpsysAbi: String = "arm64-v8a", over: (List<String>) -> ShellResult? = { null }): FakeShell {
        var pidCalls = 0
        return FakeShell { a ->
            over(a) ?: when {
                a[0] == "pidof" -> ShellResult(0, if (pidCalls++ < 2) "" else "77\n")
                a[0] == "getprop" && a[1] == "ro.boot.qemu" -> ShellResult(0, "\n")
                a[0] == "getprop" && a[1] == "ro.kernel.qemu" -> ShellResult(0, "\n")
                a[0] == "getprop" && a[1] == "ro.hardware" -> ShellResult(0, "qcom\n")
                a[0] == "getprop" && a[1] == "ro.debuggable" -> ShellResult(0, "$debuggable\n")
                a[0] == "getprop" && a[1] == "ro.product.cpu.abi" -> ShellResult(0, "arm64-v8a\n")
                a[0] == "getprop" && a[1].startsWith("wrap.") -> ShellResult(0, "\n")  // teléfono: nunca hubo wrap
                // dumpsys con libdir legacy de forma limpia (sin '==': así substringBefore('=') aísla la ruta en los tests).
                a[0] == "dumpsys" -> ShellResult(0, "legacyNativeLibraryDir=/data/app/com.x-1/lib\nprimaryCpuAbi=$dumpsysAbi secondaryCpuAbi=null\n")
                a[0] == "ls" && a[1] == "-d" -> ShellResult(0, a[2] + "\n")    // la carpeta de libs existe
                a[0] == "ls" && a[1] == "-Z" -> ShellResult(0, "")             // sin hermano → contexto apk_data_file por defecto
                a[0] == "stat" && a[1] == "-c" && a[2] == "%C" -> ShellResult(0, "u:object_r:app_data_file:s0:c246,c257,c512,c768\n")
                a[0] == "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                else -> happy(a)
            }
        }
    }

    @Test fun emulatorUsesWrapNotAttachAgent() {
        val p = pidof("", "77\n")
        val sh = FakeShell { p(it) ?: if (it[0] == "cat") ShellResult(0, "0: 00 @inspector.77\n") else happy(it) }
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.setprops().any { it[1] == "wrap.com.x" && it[2].isNotEmpty() })
        assertTrue(sh.cmds.none { it[0] == "resetprop" })
        assertTrue(sh.cmds.none { it.contains("attach-agent") })
        assertTrue(sh.cmds.none { it[0] == "dumpsys" })  // en emulador no se consulta ABI: una app solo-x86 lanza igual
    }

    /**
     * Camino físico PRIMARIO: montar el agente en la carpeta de libs de la app (apk_data_file, el único tipo confiable
     * bajo MIUI) y adjuntar por un symlink de ruta LIMPIA en el data dir de la app `/data/data/<pkg>/iv_<N>.so` (la ruta
     * real lleva '==' y attach-agent corta en el primer '='; el symlink en /data/ heredaría system_data_root_file, que la
     * app no puede leer). Se verifica cp→nativeLibDir + chcon(contexto hermano) + ln -s en el data dir + chcon -h al
     * contexto del data dir + attach por el symlink + rm de ambos tras la espera del socket.
     */
    @Test fun lateAttachRetriesTheDebuggableRestoreAndReportsIfItStaysOn() {
        var fails = 1
        val sh = physical("0", over = { if (it == listOf("resetprop", "ro.debuggable", "0")) ShellResult(if (fails-- > 0) 1 else 0, "") else null })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))  // 2º intento restaura
        assertEquals(2, sh.cmds.count { it == listOf("resetprop", "ro.debuggable", "0") })
        val stuck = physical("0", over = { if (it == listOf("resetprop", "ro.debuggable", "0")) ShellResult(1, "") else null })
        assertTrue(daemon(stuck, registry(), setOf("com.x")).handle("launch com.x 1", 10213).startsWith("err ro.debuggable"))
    }

    @Test fun physicalStagesInNativeLibDirAndAttachesViaCleanSymlink() {
        val ctx = "u:object_r:apk_data_file:s0"
        val dataCtx = "u:object_r:app_data_file:s0:c246,c257,c512,c768"
        val sh = physical("1", over = { if (it[0] == "ls" && it[1] == "-Z") ShellResult(0, "$ctx libmain.so\n") else null })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        val libDir = "/data/app/com.x-1/lib/arm64"  // legacyNativeLibraryDir + isa(arm64-v8a)
        val cp = sh.cmds.single { it[0] == "cp" && it[2].startsWith(libDir) }
        assertEquals("/data/local/tmp/inspectord/libinspector.so", cp[1])
        val staged = cp[2]
        assertTrue(staged, staged.startsWith("$libDir/libnative_metrics_") && staged.endsWith(".so"))
        assertTrue(sh.cmds.contains(listOf("chcon", ctx, staged)))   // contexto apk_data_file del hermano
        assertTrue(sh.cmds.contains(listOf("chmod", "644", staged)))
        // symlink en el data dir de la app → el .so real; attach usa el symlink (sin '=')
        val ln = sh.cmds.single { it[0] == "ln" }
        assertEquals(listOf("ln", "-sf", staged, ln[3]), ln)
        val link = ln[3]
        assertTrue(link, link.startsWith("/data/data/com.x/nm_") && link.endsWith(".so") && !link.contains('='))
        // el symlink queda con el contexto del data dir (chcon -h = etiqueta el symlink, no el destino)
        assertTrue(sh.cmds.contains(listOf("chcon", "-h", dataCtx, link)))
        assertEquals("$link=uid=10213;proc=com.x;trace=1", sh.cmds.single { it.contains("attach-agent") }[4])
        // finally borra SOLO el symlink DESPUÉS del socket; el .so montado se conserva (si se borrara, en maps saldría "(deleted)" → libranger lo marca)
        val socketCat = sh.cmds.indexOfLast { it[0] == "cat" }
        assertTrue("orden: ${sh.cmds}", socketCat < sh.cmds.indexOfLast { it == listOf("rm", "-f", link) })
        assertTrue("el .so montado se conserva: ${sh.cmds}", sh.cmds.none { it == listOf("rm", "-f", staged) })
    }

    /**
     * Redmi (verificación final): con `attach-agent` tardío el agente entraba ~0,7 s después de arrancar la app y se perdían los
     * `<clinit>` y `Application.onCreate`. Con API >= 28 se adjunta durante bindApplication (`am start --attach-agent-bind`),
     * antes del código de la app; mismo `.so` montado y symlink, borrados tras el socket; sin `attach-agent`.
     */
    @Test fun physicalAttachesDuringBindApplicationOnApi28Plus() {
        val sh = physical("1", over = { if (it[0] == "getprop" && it[1] == "ro.build.version.sdk") ShellResult(0, "31\n") else null })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        val start = sh.cmds.single { it[0] == "am" && it[1] == "start" }
        assertEquals("--attach-agent-bind", start[2])
        val link = start[3].substringBefore('=')
        assertEquals("$link=uid=10213;proc=com.x;trace=1", start[3]); assertEquals(listOf("-n", "com.x/.Main"), start.subList(4, 6))
        assertTrue(link, link.startsWith("/data/data/com.x/nm_") && link.endsWith(".so"))
        val staged = sh.cmds.single { it[0] == "cp" && it[2].contains("/lib/") }[2]
        assertEquals(listOf("ln", "-sf", staged, link), sh.cmds.single { it[0] == "ln" })
        assertTrue(sh.cmds.indexOf(sh.cmds.single { it[0] == "ln" }) < sh.cmds.indexOf(start))
        assertTrue(sh.cmds.none { it.contains("attach-agent") })
        val socketCat = sh.cmds.indexOfLast { it[0] == "cat" }
        assertTrue("orden: ${sh.cmds}", socketCat < sh.cmds.indexOfLast { it == listOf("rm", "-f", link) } && socketCat < sh.cmds.indexOfLast { it == listOf("rm", "-f", staged) })
    }

    /**
     * Con `ro.debuggable=0` el bind no se intenta (API 29-32: la comprobación de AMS corre en un hilo de system_server sin catch y
     * lo tumba; API 33+: AMS la ignora y la app arranca sin agente): se usa el attach tardío de siempre, con su toggle de ro.debuggable.
     */
    @Test fun physicalWithoutDebuggableNeverBindsAndUsesLateAttach() {
        for (sdk in listOf("31", "33")) {
            val sh = physical("0", over = { if (it[0] == "getprop" && it[1] == "ro.build.version.sdk") ShellResult(0, sdk + "\n") else null })
            assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
            assertTrue("API $sdk: ${sh.cmds}", sh.cmds.none { it.contains("--attach-agent-bind") })
            assertTrue(sh.cmds.contains(listOf("am", "start", "-n", "com.x/.Main")))
            assertEquals("77", sh.cmds.single { it.contains("attach-agent") }[3])
            assertTrue(sh.cmds.contains(listOf("resetprop", "ro.debuggable", "1")) && sh.cmds.contains(listOf("resetprop", "ro.debuggable", "0")))
        }
    }

    /** Si `am start --attach-agent-bind` falla (opción desconocida o proceso no depurable), sigue el attach tardío de siempre. */
    @Test fun physicalBindFailureFallsBackToLateAttach() {
        val sh = physical("1", over = {
            when {
                it[0] == "getprop" && it[1] == "ro.build.version.sdk" -> ShellResult(0, "31\n")
                it[0] == "am" && it.getOrNull(2) == "--attach-agent-bind" -> ShellResult(0, "Error: Unknown option: --attach-agent-bind")
                else -> null
            }
        })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.cmds.contains(listOf("am", "start", "-n", "com.x/.Main")))
        assertEquals("77", sh.cmds.single { it.contains("attach-agent") }[3])
    }

    /** El eco de `am start` con un componente "ErrorActivity"/"ExceptionHandler" no es un rechazo: el bind sigue (sin attach tardío). */
    @Test fun physicalBindNotRefusedByComponentNameContainingError() {
        val sh = physical("1", over = {
            when {
                it[0] == "getprop" && it[1] == "ro.build.version.sdk" -> ShellResult(0, "31\n")
                it[0] == "am" && it.getOrNull(2) == "--attach-agent-bind" -> ShellResult(0, "Starting: Intent { cmp=com.x/.ErrorActivity ExceptionHandler }")
                else -> null
            }
        })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.cmds.none { it.contains("attach-agent") })
        // un rechazo real (línea que empieza por Exception) sí cae al attach tardío
        val bad = physical("1", over = {
            when {
                it[0] == "getprop" && it[1] == "ro.build.version.sdk" -> ShellResult(0, "31\n")
                it[0] == "am" && it.getOrNull(2) == "--attach-agent-bind" -> ShellResult(0, "Starting: Intent { cmp=com.x/.Main }\nException occurred while executing 'start':\n")
                else -> null
            }
        })
        assertEquals("ok 77", daemon(bad, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertEquals("77", bad.cmds.single { it.contains("attach-agent") }[3])
    }

    private val ECHO = "Starting: Intent { cmp=com.x/.ErrorActivity }"

    /** Un launcher llamado ErrorActivity: el eco exitoso de `am start` no es un rechazo (emulador/wrap, am start sin bind, attach-agent). */
    @Test fun emulatorAmStartEchoWithErrorComponentIsNotRefused() {
        val p = pidof("", "77\n")
        val sh = FakeShell { p(it) ?: if (it[0] == "cat") ShellResult(0, "0: 00 @inspector.77\n") else if (it[0] == "am") ShellResult(0, ECHO) else happy(it) }
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun physicalLateAttachAmStartEchoWithErrorComponentIsNotRefused() {
        val sh = physical("0", over = { if (it[0] == "am") ShellResult(0, ECHO) else null })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun physicalAttachAgentEchoWithErrorComponentIsNotRefused() {
        val sh = physical("0", over = { if (it.contains("attach-agent")) ShellResult(0, ECHO) else null })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun nativelibDirUnresolvedErrors() {
        // dumpsys sin libdir ni ABI mapeable → err nativelib-dir, sin am start ni attach
        val noDir = physical("1", over = { if (it[0] == "dumpsys") ShellResult(0, "primaryCpuAbi=null secondaryCpuAbi=null\n") else null })
        assertEquals("err nativelib-dir", daemon(noDir, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(noDir.cmds.none { it[0] == "am" && it[1] == "start" })
        assertTrue(noDir.cmds.none { it.contains("attach-agent") })
        // carpeta resuelta pero inexistente (ls -d falla) → también err nativelib-dir
        val missing = physical("1", over = { if (it[0] == "ls" && it[1] == "-d") ShellResult(1, "No such file") else null })
        assertEquals("err nativelib-dir", daemon(missing, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun physicalUsesStealthAttachAgent() {
        val sh = physical("0")
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        // sigiloso: ni un setprop wrap.* (con "" también: crearía la propiedad vacía, detectable)
        assertTrue(sh.setprops().toString(), sh.setprops().none { it[1].startsWith("wrap.") })
        val attachCmd = sh.cmds.first { it.contains("attach-agent") }
        assertEquals("77", attachCmd[3])
        assertTrue(attachCmd[4], attachCmd[4].endsWith("=uid=10213;proc=com.x;trace=1"))
        val link = attachCmd[4].substringBefore('=')
        val staged = sh.cmds.single { it[0] == "cp" && it[2].contains("/lib/") }[2]
        // orden: cp del .so < ln del symlink < resetprop 1 < attach < resetprop 0 < espera del socket < rm de ambos
        val cp = sh.cmds.indexOfFirst { it[0] == "cp" && it[2] == staged }
        val ln = sh.cmds.indexOfFirst { it[0] == "ln" }
        val dbgOn = sh.cmds.indexOfFirst { it[0] == "resetprop" && it[2] == "1" }
        val attach = sh.cmds.indexOfFirst { it.contains("attach-agent") }
        val dbgOff = sh.cmds.indexOfFirst { it[0] == "resetprop" && it[2] == "0" }
        val socketCat = sh.cmds.indexOfLast { it[0] == "cat" }
        val rmLink = sh.cmds.indexOfLast { it == listOf("rm", "-f", link) }
        assertTrue("orden: ${sh.cmds}", cp in 0 until ln && ln < dbgOn && dbgOn < attach && attach < dbgOff && dbgOff < socketCat && socketCat < rmLink)
        assertTrue("el .so montado se conserva: ${sh.cmds}", sh.cmds.none { it == listOf("rm", "-f", staged) })
    }

    @Test fun physicalDoesNotToggleDebuggableWhenAlreadyOn() {
        val sh = physical("1")
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.cmds.none { it[0] == "resetprop" })  // ya viene en 1 (Redmi): no se toca
        assertTrue(sh.cmds.any { it.contains("attach-agent") })
    }

    @Test fun physicalAttachFailureRestoresDebuggableAndRemovesLinkKeepingStaged() {
        val sh = physical("0", over = { if (it.contains("attach-agent")) ShellResult(1, "boom") else null })
        val r = daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213)
        assertTrue(r, r.startsWith("err attach-agent"))
        assertTrue(sh.cmds.contains(listOf("resetprop", "ro.debuggable", "0")))  // restaura aunque falle el attach
        val link = sh.cmds.first { it.contains("attach-agent") }[4].substringBefore('=')
        val staged = sh.cmds.single { it[0] == "cp" && it[2].contains("/lib/") }[2]
        assertTrue(sh.cmds.contains(listOf("rm", "-f", link)))    // symlink borrado; el .so montado se conserva (anti-tamper)
        assertTrue(sh.cmds.none { it == listOf("rm", "-f", staged) })
    }

    @Test fun physicalCpFailureAbortsBeforeSymlinkAndToggle() {
        // solo el cp del .so montado (nombre libnative_metrics_*) falla; el de stageAgent (libinspector.so.*.tmp) no
        val sh = physical("0", over = { if (it[0] == "cp" && it[2].substringAfterLast('/').startsWith("libnative_metrics_")) ShellResult(1, "no") else null })
        assertEquals("err cp-agent", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.cmds.none { it[0] == "ln" })         // ni se llegó al symlink
        assertTrue(sh.cmds.none { it[0] == "resetprop" })  // ni al toggle
    }

    @Test fun physicalSymlinkFailureReported() {
        val sh = physical("0", over = { if (it[0] == "ln") ShellResult(1, "boom") else null })
        assertEquals("err symlink", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.cmds.none { it.contains("attach-agent") })  // no se adjunta si el symlink falló
        assertTrue(sh.cmds.none { it[0] == "resetprop" })
    }

    @Test fun sepolicyRuleGrantsAppAccessToInspectorFile() {
        val rel = "magisk/app-inspector/sepolicy.rule"
        var base: File? = File("").absoluteFile  // el working dir de los tests varía (raíz o módulo app)
        var f: File? = null
        while (base != null && f == null) {
            f = File(base, rel).takeIf { it.exists() }
            base = base.parentFile
        }
        f ?: error("no encuentro $rel desde ${File("").absolutePath}")
        val t = f.readText()
        assertTrue(t, t.contains("type inspector_file file_type data_file_type"))
        // la app objetivo lee/mapea/ejecuta el .so (dlopen) y transita el dir
        val fileRule = t.lines().first { it.trimStart().startsWith("allow untrusted_app ") && it.contains("inspector_file file") }
        assertTrue(fileRule, fileRule.contains("execute") && fileRule.contains("map") && fileRule.contains("read"))
        assertTrue(t, t.lines().any { it.trimStart().startsWith("allow untrusted_app ") && it.contains("inspector_file dir") && it.contains("search") })
        assertTrue(t, t.contains("untrusted_app_all inspector_file file"))
        assertTrue(t, t.contains("isolated_app") && t.contains("inspector_file file"))
    }

    @Test fun physicalCfgGoesToAppDataDirWithItsContextAndIsRemoved() {
        val files = mutableMapOf<String, String>()
        val sh = physical("1")
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, writeFile = { p, t -> files[p] = t })
        val body = "allow call\n".toByteArray()
        assertEquals("ok 77", d.handle("launch com.x 1 cfg=${body.size}", 10213, body))
        val path = files.keys.single()
        assertTrue(path, Regex("^/data/data/com\\.x/iv_\\d+\\.cfg$").matches(path))  // data dir de la app, no /data/local/tmp
        val attach = sh.cmds.first { it.contains("attach-agent") }[4]
        assertTrue(attach, attach.contains(";cfg=$path"))
        val chcon = sh.cmds.indexOfFirst { it[0] == "chcon" && it.last() == path }
        // -h: si la app cambia el cfg por un symlink, root etiqueta el symlink y no su destino; y sin chmod por ruta (sigue
        // symlinks): el modo 644 lo pone writeNew sobre el archivo recién creado, sin seguir enlaces.
        assertTrue(sh.cmds.toString(), chcon > 0 && sh.cmds[chcon].subList(1, 3) == listOf("-h", "u:object_r:app_data_file:s0:c246,c257,c512,c768"))
        assertTrue(sh.cmds.toString(), sh.cmds.none { it[0] == "chmod" && it.last() == path })
        assertTrue(chcon < sh.cmds.indexOfFirst { it.contains("attach-agent") })
        assertTrue(sh.cmds.indexOfLast { it == listOf("rm", "-f", path) } > sh.cmds.indexOfLast { it[0] == "cat" })  // borrado tras el socket
    }

    @Test fun trustSnapshotDetectsUidApkAndUninstall() {
        val base = TrustSnapshot(10200, "/data/app/a/base.apk", 100)
        assertTrue(base.stillTrusted(base))
        assertFalse(TrustSnapshot(10201, "/data/app/a/base.apk", 100).stillTrusted(base))  // uid reusado
        assertFalse(TrustSnapshot(10200, "/data/app/b/base.apk", 100).stillTrusted(base))
        assertFalse(TrustSnapshot(10200, "/data/app/a/base.apk", 101).stillTrusted(base))
        assertFalse(TrustSnapshot(null, null, null).stillTrusted(base))
        val sh = FakeShell { a -> when {
            a[0] == "pm" -> ShellResult(0, "package:/data/app/a/base.apk\n")
            a[2] == "%u" -> ShellResult(0, "10200\n")
            else -> ShellResult(0, "100\n")
        } }
        assertEquals(base, TrustSnapshot.read(sh))
    }

    /**
     * `procs=` en físico (Task 2b): el principal se adjunta igual que siempre y el proceso hijo
     * (`com.x:streaming`) se adjunta por su propio watcher, reusando la misma secuencia de attach, con sus
     * propias opts (`proc=com.x:streaming`, mismo `webviewdbg=1`) y sin doble attach si ya tiene socket.
     */
    /** Teléfono con hijos: pid del principal = 76+n (n = cantidad de `am start`); [child] da el pid de cada hijo por llamada (""=no existe). */
    private inner class ChildPhone(val child: (proc: String, call: Int) -> String, val preAttached: Set<Int> = emptySet(), val attachFails: Set<Int> = emptySet()) {
        var starts = 0
        val sockets = preAttached.toMutableSet()
        private val calls = HashMap<String, Int>()
        val shell = FakeShell { a ->
            when {
                a[0] == "pidof" && a[1] == "com.x" -> ShellResult(0, if (starts == 0) "" else "${76 + starts}\n")
                a[0] == "pidof" -> ShellResult(0, child(a[1], calls.merge(a[1], 1, Int::plus)!! - 1))
                a[0] == "am" && a[1] == "start" -> { starts++; ShellResult(0, "") }
                a[0] == "getprop" && a[1] == "ro.hardware" -> ShellResult(0, "qcom\n")
                a[0] == "getprop" && a[1] == "ro.debuggable" -> ShellResult(0, "1\n")
                a[0] == "getprop" && a[1] == "ro.product.cpu.abi" -> ShellResult(0, "arm64-v8a\n")
                a[0] == "getprop" && (a[1] == "ro.boot.qemu" || a[1] == "ro.kernel.qemu" || a[1].startsWith("wrap.")) -> ShellResult(0, "\n")
                a[0] == "dumpsys" -> ShellResult(0, "legacyNativeLibraryDir=/data/app/com.x-1/lib\nprimaryCpuAbi=arm64-v8a secondaryCpuAbi=null\n")
                a[0] == "ls" && a[1] == "-d" -> ShellResult(0, a[2] + "\n")
                a[0] == "ls" && a[1] == "-Z" -> ShellResult(0, "")
                a[0] == "stat" && a[1] == "-c" && a[2] == "%C" -> ShellResult(0, "u:object_r:app_data_file:s0:c246\n")
                a[0] == "cmd" && a.getOrNull(2) == "attach-agent" -> {
                    val pid = a[3].toInt()
                    if (pid in attachFails) ShellResult(1, "boom") else { sockets += pid; ShellResult(0, "") }
                }
                a[0] == "cat" -> ShellResult(0, (sockets + (76 + starts)).joinToString("") { "0: 00 @inspector.$it\n" })
                else -> happy(a)
            }
        }
        fun attachesOf(pid: Int) = shell.cmds.filter { it.contains("attach-agent") && it[3] == "$pid" }
    }

    private fun childDaemon(sh: Shell, async: (() -> Unit) -> Unit = { it() }) =
        InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, childWaitMs = 20, childPollMs = 1,
            writeFile = { _, _ -> }, runAsync = async)

    @Test fun physicalAttachesToChildProcess() {
        val ph = ChildPhone({ _, n -> if (n == 0) "" else "99\n" })  // 1ª llamada = pids previos
        assertEquals("ok 77", childDaemon(ph.shell).handle("launch com.x 1 procs=com.x:streaming webviewdbg=1", 10213))
        val main = ph.attachesOf(77).single()
        assertTrue(main[4], main[4].endsWith("=uid=10213;proc=com.x;trace=1;webviewdbg=1"))
        val child = ph.attachesOf(99).single()
        assertTrue(child[4], child[4].endsWith("=uid=10213;proc=com.x:streaming;trace=1;webviewdbg=1"))
        assertFalse(child[4], child[4].contains("cfg="))
        val linkChild = child[4].substringBefore('=')
        assertTrue(main[4].substringBefore('=') != linkChild)
        // limpieza del hijo: solo el symlink, después de confirmar el socket; el .so montado se conserva (anti-tamper)
        val stagedChild = ph.shell.cmds.filter { it[0] == "cp" && it[2].contains("/lib/") }[1][2]
        assertTrue(ph.shell.cmds.contains(listOf("ln", "-sf", stagedChild, linkChild)))
        val socketCat = ph.shell.cmds.indexOfLast { it[0] == "cat" }
        assertTrue(socketCat < ph.shell.cmds.indexOfLast { it == listOf("rm", "-f", linkChild) })
        assertTrue(ph.shell.cmds.none { it == listOf("rm", "-f", stagedChild) })
    }

    @Test fun physicalChildAlreadyAttachedSkipsReinject() {
        val ph = ChildPhone({ _, n -> if (n == 0) "" else "99\n" }, preAttached = setOf(99))
        assertEquals("ok 77", childDaemon(ph.shell).handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertTrue(ph.attachesOf(99).isEmpty())
    }

    @Test fun physicalMainReturnsOkAndChildThatNeverAppearsIsNotInjected() {
        val ph = ChildPhone({ _, _ -> "" })
        assertEquals("ok 77", childDaemon(ph.shell).handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertEquals(1, ph.shell.cmds.count { it.contains("attach-agent") })  // solo el principal
        assertEquals(1, ph.shell.cmds.count { it[0] == "cp" && it[2].contains("/lib/") })
        assertEquals(1, ph.shell.cmds.count { it[0] == "ln" })
    }

    @Test fun physicalMainReturnsBeforeChildWatcherRuns() {
        val ph = ChildPhone({ _, n -> if (n == 0) "" else "99\n" })
        val tasks = mutableListOf<() -> Unit>()
        assertEquals("ok 77", childDaemon(ph.shell) { tasks += it }.handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertEquals(1, tasks.size)
        assertTrue(ph.attachesOf(99).isEmpty())  // el watcher aún no corrió
        tasks.single()()
        assertEquals(1, ph.attachesOf(99).size)
    }

    @Test fun physicalSeveralProcsEachAttachWithOwnProcName() {
        val ph = ChildPhone({ p, n -> if (n == 0) "" else if (p.endsWith(":a")) "98\n" else "99\n" })
        val tasks = mutableListOf<() -> Unit>()
        assertEquals("ok 77", childDaemon(ph.shell) { tasks += it }.handle("launch com.x 1 procs=com.x:a,com.x:b", 10213))
        assertEquals(2, tasks.size)
        tasks.forEach { it() }
        assertTrue(ph.attachesOf(98).single()[4].contains(";proc=com.x:a;"))
        assertTrue(ph.attachesOf(99).single()[4].contains(";proc=com.x:b;"))
    }

    @Test fun physicalRelaunchInvalidatesOldChildWatcher() {
        val ph = ChildPhone({ _, n -> if (n < 2) "" else "99\n" })
        val tasks = mutableListOf<() -> Unit>()
        val d = childDaemon(ph.shell) { tasks += it }
        assertEquals("ok 77", d.handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertEquals("ok 78", d.handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertEquals(2, tasks.size)
        tasks[0]()  // watcher viejo: generación obsoleta
        assertTrue(ph.attachesOf(99).isEmpty())
        tasks[1]()
        assertEquals(1, ph.attachesOf(99).size)
    }

    @Test fun physicalStopInvalidatesChildWatcher() {
        val ph = ChildPhone({ _, n -> if (n == 0) "" else "99\n" })
        val tasks = mutableListOf<() -> Unit>()
        val d = childDaemon(ph.shell) { tasks += it }
        d.handle("launch com.x 1 procs=com.x:streaming", 10213)
        d.handle("stop com.x", 10213)
        tasks.single()()
        assertTrue(ph.attachesOf(99).isEmpty())
    }

    @Test fun physicalChildPreviousPidIsExcluded() {
        // el hijo viejo (55) sobrevive al force-stop: no es el nuevo; el nuevo es 99
        val ph = ChildPhone({ _, n -> if (n < 2) "55\n" else "55 99\n" })
        assertEquals("ok 77", childDaemon(ph.shell).handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertTrue(ph.attachesOf(55).isEmpty())
        assertEquals(1, ph.attachesOf(99).size)
    }

    @Test fun physicalChildWatcherErrorIsContainedAndMainStaysOk() {
        val ph = ChildPhone({ _, n -> if (n == 0) "" else throw IllegalStateException("boom") })
        assertEquals("ok 77", childDaemon(ph.shell).handle("launch com.x 1 procs=com.x:streaming", 10213))
        assertTrue(ph.attachesOf(99).isEmpty())
    }

    @Test fun physicalTwoWatchersSamePidAttachOnlyOnce() {
        // dos watchers (p.ej. de procs repetidos entre launches con la misma generación) sobre el mismo pid: el 2º ve el socket
        val ph = ChildPhone({ _, n -> if (n == 0) "" else "99\n" })
        val tasks = mutableListOf<() -> Unit>()
        childDaemon(ph.shell) { tasks += it }.handle("launch com.x 1 procs=com.x:a,com.x:b", 10213)
        tasks.forEach { it() }  // a y b resuelven al mismo pid 99
        assertEquals(1, ph.attachesOf(99).size)
    }

    @Test fun abi32Rejected() {
        val sh = physical(dumpsysAbi = "armeabi-v7a")
        assertEquals("err abi", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue(sh.setprops().isEmpty())
        assertTrue(sh.cmds.none { it[0] == "am" })
        assertTrue(StealthLaunch.is32BitApp(FakeShell { ShellResult(0, "primaryCpuAbi=armeabi-v7a\n") }, "com.x"))
        assertFalse(StealthLaunch.is32BitApp(FakeShell { ShellResult(0, "primaryCpuAbi=arm64-v8a\n") }, "com.x"))
        assertFalse(StealthLaunch.is32BitApp(FakeShell { ShellResult(0, "primaryCpuAbi=null\n") }, "com.x"))
    }

    @Test fun emulatorDetectionProps() {
        assertTrue(StealthLaunch.isEmulator(FakeShell { if (it[1] == "ro.boot.qemu") ShellResult(0, "1\n") else ShellResult(0, "") }))
        assertTrue(StealthLaunch.isEmulator(FakeShell { if (it[1] == "ro.hardware") ShellResult(0, "ranchu\n") else ShellResult(0, "") }))
        assertFalse(StealthLaunch.isEmulator(FakeShell { if (it[1] == "ro.hardware") ShellResult(0, "qcom\n") else ShellResult(0, "") }))
    }

    // ---- goLate: attach al proceso vivo sin relanzar (anti-tamper SecNeo) ----

    /** Shell físico para goLate: pidof siempre [pid] (muere desde la llamada [pidDiesFromCall]); libs con/sin packer; dumpsys con foco de [focus]; socket presente desde la llamada [socketFromCall] a cat. */
    private fun goLateShell(packer: Boolean = true, focus: String = "com.x", pid: String = "77", socketFromCall: Int = 1, pidDiesFromCall: Int = Int.MAX_VALUE): FakeShell {
        var catN = 0; var pidN = 0
        return physical("1", over = {
            when {
                it[0] == "pidof" -> ShellResult(0, if (pidN++ >= pidDiesFromCall) "" else "$pid\n")
                it[0] == "ls" && it.size == 2 && it[1].startsWith("/data/app") ->
                    ShellResult(0, if (packer) "libc++_shared.so\nlibDexHelper.so\nlibranger-jni.so\n" else "libc++_shared.so\nlibijkplayer.so\n")
                it[0] == "dumpsys" && it.getOrNull(1) == "activity" -> ShellResult(0, "    mResumedActivity: ActivityRecord{x u0 $focus/.Main t1}")
                it[0] == "cat" && it[1] == "/proc/net/unix" -> ShellResult(0, if (catN++ >= socketFromCall) "0: 00 @inspector.$pid\n" else "")
                else -> null
            }
        })
    }

    @Test fun goLateAutoDetectsPackerAndAttachesToLivePidWithoutRelaunch() {
        val sh = goLateShell(packer = true)
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue("sin force-stop: ${sh.cmds}", sh.cmds.none { it[0] == "am" && it.getOrNull(1) == "force-stop" })
        assertTrue("sin am start: ${sh.cmds}", sh.cmds.none { it[0] == "am" && it.getOrNull(1) == "start" })
        assertTrue("attach al pid vivo 77: ${sh.cmds}", sh.cmds.any { it.contains("attach-agent") && it.contains("77") })
    }

    @Test fun goLateByFlagWithoutPacker() {
        val sh = goLateShell(packer = false)
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1 late=1", 10213))
        assertTrue("sin force-stop: ${sh.cmds}", sh.cmds.none { it[0] == "am" && it.getOrNull(1) == "force-stop" })
        assertTrue("attach al pid vivo: ${sh.cmds}", sh.cmds.any { it.contains("attach-agent") })
    }

    @Test fun normalPathWhenNoPackerAndNoLateFlag() {
        val sh = goLateShell(packer = false)   // sin packer, sin late → camino de hoy (regresión protegida)
        daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213)
        assertTrue("con force-stop: ${sh.cmds}", sh.cmds.any { it[0] == "am" && it.getOrNull(1) == "force-stop" })
    }

    @Test fun goLateWaitsForForegroundBeforeAttaching() {
        // App que NO corría: la lanzamos (sin force-stop) y esperamos su foreground antes de adjuntar.
        var dumpN = 0; var pidN = 0; var catN = 0
        val sh = physical("1", over = {
            when {
                it[0] == "pidof" -> ShellResult(0, if (pidN++ == 0) "" else "77\n")   // no corría; aparece tras am start
                it[0] == "ls" && it.size == 2 && it[1].startsWith("/data/app") -> ShellResult(0, "libDexHelper.so\n")
                it[0] == "am" && it.getOrNull(1) == "start" -> ShellResult(0, "")
                it[0] == "dumpsys" && it.getOrNull(1) == "activity" -> ShellResult(0, if (dumpN++ == 0) "  mResumedActivity: u0 com.otra/.X t9" else "  mResumedActivity: u0 com.x/.Main t1")
                it[0] == "cat" && it[1] == "/proc/net/unix" -> ShellResult(0, if (catN++ >= 1) "0: 00 @inspector.77\n" else "")
                else -> null
            }
        })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue("lanzó la app (no corría): ${sh.cmds}", sh.cmds.any { it[0] == "am" && it.getOrNull(1) == "start" })
        assertTrue("esperó el foreground (>=2 dumpsys): $dumpN", dumpN >= 2)
        assertTrue("adjuntó tras asentar: ${sh.cmds}", sh.cmds.any { it.contains("attach-agent") && it.contains("77") })
    }

    @Test fun goLateYaVivaNoEsperaForeground() {
        // App que YA corría (pasó su splash): se adjunta por margen pid-estable, SIN esperar foreground (exigírselo
        // colgaría ~settleWaitMs a una app ya viva en background). No debe consultar dumpsys ni relanzar.
        var dumpN = 0; var catN = 0
        val sh = physical("1", over = {
            when {
                it[0] == "pidof" -> ShellResult(0, "77\n")   // viva todo el tiempo
                it[0] == "ls" && it.size == 2 && it[1].startsWith("/data/app") -> ShellResult(0, "libDexHelper.so\n")
                it[0] == "dumpsys" && it.getOrNull(1) == "activity" -> { dumpN++; ShellResult(0, "  mResumedActivity: u0 com.otra/.X t9") }  // nunca foreground
                it[0] == "cat" && it[1] == "/proc/net/unix" -> ShellResult(0, if (catN++ >= 1) "0: 00 @inspector.77\n" else "")
                else -> null
            }
        })
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertEquals("app ya viva: no espera foreground (0 dumpsys): $dumpN", 0, dumpN)
        assertTrue("sin am start: ${sh.cmds}", sh.cmds.none { it[0] == "am" && it.getOrNull(1) == "start" })
        assertTrue("adjunta al pid vivo 77: ${sh.cmds}", sh.cmds.any { it.contains("attach-agent") && it.contains("77") })
    }

    @Test fun goLateReturnsErrorIfPidDiesBeforeSettling() {
        val sh = goLateShell(packer = true, pidDiesFromCall = 1)  // vivo al detectar, muere en waitSettled
        val r = daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213)
        assertTrue("err por pid muerto: $r", r.startsWith("err"))
        assertTrue("no relanza (usa el pid vivo): ${sh.cmds}", sh.cmds.none { it[0] == "am" && it.getOrNull(1) == "start" })
        assertTrue("no attach si murió: ${sh.cmds}", sh.cmds.none { it.contains("attach-agent") })
    }

    @Test fun goLateSkipsReinjectWhenAgentAlreadyPresent() {
        val sh = goLateShell(packer = true, socketFromCall = 0)  // socket presente desde el inicio
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
        assertTrue("no re-inyecta: ${sh.cmds}", sh.cmds.none { it.contains("attach-agent") })
        assertTrue("sin force-stop: ${sh.cmds}", sh.cmds.none { it[0] == "am" && it.getOrNull(1) == "force-stop" })
    }
}
