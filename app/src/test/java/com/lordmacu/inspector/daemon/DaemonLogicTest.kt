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
        "mv" -> if (argv.last().endsWith(".cfg.in")) ShellResult(1, "No such file") else ShellResult(0, "") // sin cfg
        "pm" -> ShellResult(0, "package:/data/app/~~x/${argv[2]}-y/base.apk\n")
        "getprop" -> ShellResult(0, "x86_64\n")
        "cmd" -> ShellResult(0, "priority=0\ncom.x/.Main\n")
        else -> ShellResult(0, "")
    }

    /** pidof: la 1ra llamada (antes de force-stop) devuelve [before]; las siguientes, [after]. */
    private fun pidof(before: String, after: String): (List<String>) -> ShellResult? {
        var n = 0
        return { argv -> if (argv[0] == "pidof") ShellResult(0, if (n++ == 0) before else after) else null }
    }

    private fun registry() = WrapRegistry(File.createTempFile("wraps", ".txt").also { it.delete() })

    private fun daemon(shell: Shell, reg: WrapRegistry, allow: Set<String>) =
        InspectorDaemon(shell, reg, { allow }, 10213, agentWaitMs = 50, writeFile = { _, _ -> })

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

    /**
     * inspectord con un cfg en files/launch/com.x.cfg: `mv` lo trae a `<copia>.in`; ahí [regular] (`test -f`), [link]
     * (`test -L`) y [size] (`stat`). [amStart] = código de `am start`.
     */
    private fun cfgShell(size: String, amStart: Int = 0, regular: Boolean = true, link: Boolean = false): FakeShell {
        val p = pidof("", "77\n")
        return FakeShell {
            p(it) ?: when {
                it[0] == "mv" && it[2] == "${InspectorDaemon.DATA_DIR}/files/launch/com.x.cfg" -> ShellResult(0, "")
                it[0] == "stat" && it.last().endsWith(".cfg.in") -> ShellResult(0, "$size\n")
                it[0] == "test" && it[1] == "-f" -> ShellResult(if (regular) 0 else 1, "")
                it[0] == "test" && it[1] == "-L" -> ShellResult(if (link) 0 else 1, "")
                it[0] == "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                it[0] == "am" && it[1] == "start" -> ShellResult(amStart, "")
                else -> happy(it)
            }
        }
    }

    @Test fun launchCopiesCfgAndPassesOption() {
        val sh = cfgShell("1234")
        var script = ""
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s", writeFile = { _, t -> script = t })
        assertEquals("ok 77", d.handle("launch com.x 1", 10213))
        val src = "${InspectorDaemon.DATA_DIR}/files/launch/com.x.cfg"
        val inbox = "/s/launch-com.x.cfg.in"
        val mv = sh.cmds.indexOf(listOf("mv", "-f", src, inbox)) // se consume una vez, sin seguir symlinks
        assertTrue(sh.cmds.toString(), mv >= 0)
        assertTrue(sh.cmds.indexOf(listOf("stat", "-c", "%s", inbox)) > mv) // se mira ya en la carpeta de root
        assertTrue(sh.cmds.none { it[0] != "mv" && it.contains(src) })
        assertTrue(sh.cmds.toString(), sh.cmds.contains(listOf("cp", inbox, "/s/launch-com.x.cfg")))
        assertTrue(sh.cmds.contains(listOf("chmod", "644", "/s/launch-com.x.cfg")))
        assertTrue(script, script.contains("=uid=10213;proc=com.x;trace=1;cfg=/s/launch-com.x.cfg'"))
        assertTrue(sh.cmds.lastIndexOf(listOf("rm", "-rf", inbox)) > sh.cmds.indexOf(listOf("cp", inbox, "/s/launch-com.x.cfg")))
        val rmCopy = sh.cmds.indexOf(listOf("rm", "-f", "/s/launch-com.x.cfg"))
        assertTrue(rmCopy > sh.cmds.indexOfFirst { it[0] == "am" && it[1] == "start" }) // la copia se borra al final
    }

    @Test fun bigCfgIsIgnored() {
        val sh = cfgShell((256 * 1024 + 1).toString())
        var script = ""
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s", writeFile = { _, t -> script = t })
        assertEquals("ok 77 cfg-ignored", d.handle("launch com.x 1", 10213))
        assertTrue(sh.cmds.none { it[0] == "cp" && it.last() == "/s/launch-com.x.cfg" })
        assertFalse(script, script.contains("cfg="))
        assertTrue(sh.cmds.contains(listOf("rm", "-rf", "/s/launch-com.x.cfg.in")))
        // exactamente 256 KiB sí entra
        assertEquals("ok 77", daemon(cfgShell((256 * 1024).toString()), registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun cfgDeletedEvenIfAmStartFails() {
        val sh = cfgShell("10", amStart = 1)
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s", writeFile = { _, _ -> })
        assertTrue(d.handle("launch com.x 1", 10213).startsWith("err am-start"))
        assertTrue(sh.cmds.contains(listOf("rm", "-f", "/s/launch-com.x.cfg")))
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
    }

    @Test fun symlinkFifoOrDeviceCfgIsIgnoredWithoutReadingIt() {
        // symlink (test -f lo sigue, test -L lo delata) y FIFO/dispositivo (test -f falla): nunca cp ni stat del original
        for (sh in listOf(cfgShell("12", link = true), cfgShell("0", regular = false))) {
            assertEquals("ok 77 cfg-ignored", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
            assertTrue(sh.cmds.none { it[0] == "cp" && it.last().endsWith(".cfg") })
            assertTrue(sh.cmds.last { it[0] == "rm" }.toString(), sh.cmds.any { it[0] == "rm" && it.last().endsWith("launch-com.x.cfg.in") })
        }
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

    @Test fun launchInfoFlagsIgnoredCfg() {
        assertEquals(DaemonClient.Launched(77, true), DaemonClient.parseLaunched("ok 77 cfg-ignored").getOrThrow())
        assertEquals(DaemonClient.Launched(77, false), DaemonClient.parseLaunched("ok 77").getOrThrow())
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
        assertTrue(DaemonClient.parsePid("err agent-timeout").isFailure)
    }

    @Test fun socketNameMatchesWholePid() {
        assertTrue(InspectorDaemon.hasAgentSocket("a\n0: 00 01 @inspector.12\nb", 12))
        assertFalse(InspectorDaemon.hasAgentSocket("0: 00 01 @inspector.123\n", 12))
        assertFalse(InspectorDaemon.hasAgentSocket("0: 00 01 @inspector.12.x\n", 12))
    }

    @Test fun cleanupKeepsPackageWhenSetpropFails() {
        val reg = registry().also { it.add("com.a"); it.add("com.b") }
        val sh = FakeShell { if (it[0] == "setprop" && it[1] == "wrap.com.a") ShellResult(1, "") else ShellResult(0, "") }
        daemon(sh, reg, emptySet()).cleanupStale()
        assertEquals(setOf("com.a"), reg.all())  // se reintenta en el próximo arranque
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
        val reg = registry().also { it.add("com.a"); it.add("com.b") }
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
        assertEquals(setOf("com.a"), WrapRegistry(f).all())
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
        assertTrue("tardó demasiado", (System.nanoTime() - t0) / 1_000_000 < 5_000)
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
}
