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
        "getprop" -> ShellResult(0, "x86_64\n")
        "cmd" -> ShellResult(0, "priority=0\ncom.x/.Main\n")
        else -> ShellResult(0, "")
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

    @Test fun agentTimeoutReportsPidAndClears() {
        val sh = FakeShell { if (it[0] == "pidof") ShellResult(0, "4321\n") else happy(it) }
        val reg = registry()
        val r = daemon(sh, reg, setOf("com.x")).handle("launch com.x 0", 0)
        assertEquals("err agent-timeout 4321", r)
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
        assertTrue(reg.all().isEmpty())
    }

    @Test fun launchOk() {
        val sh = FakeShell {
            when (it[0]) {
                "pidof" -> ShellResult(0, "77\n")
                "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                else -> happy(it)
            }
        }
        assertEquals("ok 77", daemon(sh, registry(), setOf("com.x")).handle("launch com.x 1", 10213))
    }

    @Test fun agentStagedToPathWithoutEquals() {
        val sh = FakeShell {
            when (it[0]) {
                "pm" -> ShellResult(0, "package:/data/app/~~ab==/com.lordmacu.inspector-cd==/base.apk\n")
                "pidof" -> ShellResult(0, "77\n")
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
        val sh = FakeShell {
            when (it[0]) {
                "pidof" -> ShellResult(0, "77\n")
                "cat" -> ShellResult(0, "0: 00 @inspector.77\n")
                else -> happy(it)
            }
        }
        var script = ""
        val d = InspectorDaemon(sh, registry(), { setOf("com.x") }, 10213, agentWaitMs = 50, writeFile = { _, t -> script = t })
        assertEquals("ok 77", d.handle("launch com.x 1 com.x. \$Proxy", 10213))
        assertTrue(script, script.contains("=uid=10213;proc=com.x;trace=1;inc=com.x.,\$Proxy'"))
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
}
