package com.lordmacu.inspector.daemon

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Varios procesos (fase 8, Task 5): `procs=`, un wrap por proceso, vencimiento de secundarios y `agents`. */
class ProcDaemonTest {
    private class Clock(var t: Long = 1_000_000L) { fun now() = t }

    private fun happy(argv: List<String>): ShellResult = when (argv[0]) {
        "pm" -> ShellResult(0, "package:/data/app/~~x/${argv[2]}-y/base.apk\n")
        "getprop" -> ShellResult(0, if (argv.getOrNull(1) == "ro.boot.qemu") "1\n" else "x86_64\n")  // emulador
        "cmd" -> ShellResult(0, "priority=0\ncom.x/.Main\n")
        else -> ShellResult(0, "")
    }

    /** pidof por nombre y /proc/net/unix fijos; [launchBefore]: 1er pidof de com.x (antes del force-stop). */
    private fun procShell(pids: Map<String, String>, unix: String = "", launchBefore: String? = null): DaemonLogicTest.FakeShell {
        var first = true
        return DaemonLogicTest.FakeShell { a ->
            when {
                a[0] == "pidof" && a[1] == "com.x" && launchBefore != null ->
                    ShellResult(0, if (first) { first = false; launchBefore } else pids["com.x"] ?: "")
                a[0] == "pidof" -> pids[a[1]]?.let { ShellResult(0, it) } ?: ShellResult(1, "")
                a[0] == "cat" -> ShellResult(0, unix)
                else -> happy(a)
            }
        }
    }

    private fun registry() = WrapRegistry(File.createTempFile("wraps", ".txt").also { it.delete() })

    private fun dm(sh: Shell, reg: WrapRegistry, clock: Clock = Clock(), files: MutableMap<String, String> = HashMap()) =
        InspectorDaemon(sh, reg, { setOf("com.x") }, 10213, agentWaitMs = 50, scriptDir = "/s",
            writeFile = { p, t -> files[p] = t }, nowMs = clock::now, secondaryTtlMs = 600_000)

    @Test fun launchWithProcsSetsOneWrapPerProcess() {
        val sh = procShell(mapOf("com.x" to "77\n"), "0: @inspector.77\n", launchBefore = "")
        val files = HashMap<String, String>(); val reg = registry(); val clock = Clock()
        assertEquals("ok 77", dm(sh, reg, clock, files).handle("launch com.x 1 procs=com.x:remoto,com.x:b", 10213))
        val sets = sh.setprops().filter { it[2].isNotEmpty() }
        assertEquals(listOf("wrap.com.x", "wrap.com.x:remoto", "wrap.com.x:b"), sets.map { it[1] })
        assertEquals("/s/wrap-com.x-1.sh", sets[1][2])
        assertTrue(files["/s/wrap-com.x-1.sh"]!!.contains("proc=com.x:remoto;trace=1"))
        assertFalse(files["/s/wrap-com.x-1.sh"]!!.contains("cfg="))
        assertEquals(mapOf<String, Long?>("wrap.com.x:remoto" to clock.t + 600_000, "wrap.com.x:b" to clock.t + 600_000), reg.all())
        assertEquals(listOf("setprop", "wrap.com.x", ""), sh.setprops().last())
    }

    @Test fun webviewdbgReachesEveryProcess() {
        val sh = procShell(mapOf("com.x" to "77\n"), "0: @inspector.77\n", launchBefore = "")
        val files = HashMap<String, String>()
        assertEquals("ok 77", dm(sh, registry(), Clock(), files).handle("launch com.x 1 procs=com.x:remoto webviewdbg=1", 10213))
        assertEquals(2, files.values.count { it.contains(";webviewdbg=1") })
        assertTrue(files.values.any { it.contains("proc=com.x;") })
        assertTrue(files.values.any { it.contains("proc=com.x:remoto;") })
    }

    @Test fun badProcessRejected() {
        val many = (1..9).joinToString(",") { "com.x:p$it" }
        for (p in listOf("com.x:../a", "otro.pkg:x", "otro.pkg", "com.x:", "", "com.x:a,,com.x:b", "com.x", "com.x:a,com.x:a", many)) {
            val sh = DaemonLogicTest.FakeShell(::happy)
            assertEquals(p, "err bad-process", dm(sh, registry()).handle("launch com.x 1 procs=$p", 10213))
            assertTrue(sh.setprops().isEmpty())
        }
        assertFalse(PackageGuard.isValidProcessName("com.x", "otro.pkg"))  // otra app: fuera de la allowlist
        assertFalse(PackageGuard.isValidProcessName("com.x", "com.xy"))
        assertFalse(PackageGuard.isValidProcessName("com.x", "com.x:"))
        assertFalse(PackageGuard.isValidProcessName("com.x", "com.x:" + "a".repeat(130)))
        assertTrue(PackageGuard.isValidProcessName("com.x", "com.x.svc"))
        assertTrue(PackageGuard.isValidProcessName("com.x", "com.x:remoto"))
    }

    @Test fun scriptPathTooLongRejected() {
        val r = ProcPlan.plan("com." + "a".repeat(60), emptyList(), InspectorDaemon.SCRIPT_DIR)
        assertEquals("script-too-long", r.exceptionOrNull()?.message)
        assertEquals(2, ProcPlan.plan("com.x", listOf("com.x:r"), "/s").getOrThrow().size)
    }

    @Test fun secondaryWrapClearedOnAgentSocket() {
        val reg = registry().also { it.add("wrap.com.x:remoto", 2_000_000L) }
        dm(procShell(mapOf("com.x:remoto" to "55\n"), "0: @inspector.5\n"), reg).sweep()
        assertEquals(setOf("wrap.com.x:remoto"), reg.all().keys)
        val sh = procShell(mapOf("com.x:remoto" to "55\n"), "0: @inspector.55\n")
        dm(sh, reg).sweep()
        assertEquals(listOf("setprop", "wrap.com.x:remoto", ""), sh.setprops().single())
        assertTrue(reg.all().isEmpty())
    }

    @Test fun secondaryWrapClearedAfter10Min() {
        val clock = Clock(); val reg = registry()
        dm(procShell(mapOf("com.x" to "77\n"), "0: @inspector.77\n", launchBefore = ""), reg, clock)
            .handle("launch com.x 0 procs=com.x:remoto", 10213)
        val quiet = procShell(emptyMap())
        val d = dm(quiet, reg, clock)
        clock.t += 599_999; d.sweep()
        assertEquals(1, reg.all().size)
        clock.t += 1; d.sweep()
        assertTrue(reg.all().isEmpty())
        assertEquals(listOf("setprop", "wrap.com.x:remoto", ""), quiet.setprops().single())
    }

    @Test fun stopClearsSecondaryWraps() {
        val reg = registry().also { it.add("wrap.com.x:remoto", 9L); it.add("wrap.com.y:r", 9L); it.add("wrap.com.x", null) }
        val sh = DaemonLogicTest.FakeShell(::happy)
        assertEquals("ok", dm(sh, reg).handle("stop com.x", 10213))
        assertTrue(sh.setprops().contains(listOf("setprop", "wrap.com.x:remoto", "")))
        assertTrue(sh.setprops().contains(listOf("setprop", "wrap.com.x", "")))
        assertEquals(setOf("wrap.com.y:r"), reg.all().keys)
        assertTrue(sh.cmds.contains(listOf("am", "force-stop", "com.x")))
    }

    @Test fun cleanupStaleClearsSecondary() {
        val f = File.createTempFile("wraps", ".txt")
        f.writeText("com.old\nwrap.com.x:remoto 1764590000000\nwrap.com.x\n")
        val reg = WrapRegistry(f)
        assertEquals(mapOf<String, Long?>("wrap.com.old" to null, "wrap.com.x:remoto" to 1764590000000L, "wrap.com.x" to null), reg.all())
        val sh = DaemonLogicTest.FakeShell(::happy)
        dm(sh, reg).cleanupStale()
        assertEquals(setOf("wrap.com.old", "wrap.com.x:remoto", "wrap.com.x"), sh.setprops().map { it[1] }.toSet())
        assertTrue(reg.all().isEmpty())
    }

    @Test fun agentsListsPidAndProcess() {
        val reg = registry().also { it.add("wrap.com.x:remoto", 9_999_999L) }
        val pids = mapOf("com.x" to "77\n", "com.x:remoto" to "88\n")
        assertEquals("ok 77:com.x,88:com.x:remoto", dm(procShell(pids, "0: @inspector.77\n1: @inspector.88\n"), reg).handle("agents com.x", 10213))
        val one = procShell(pids, "0: @inspector.77\n")
        assertEquals("ok 77:com.x", dm(one, reg).handle("agents com.x", 10213))
        assertEquals("err bad-package", dm(one, reg).handle("agents ../x", 10213))
    }

    @Test fun mainWrapStillClearedInFinally() {
        val sh = DaemonLogicTest.FakeShell { if (it[0] == "am" && it[1] == "start") ShellResult(1, "boom") else happy(it) }
        val reg = registry()
        val r = dm(sh, reg).handle("launch com.x 1 procs=com.x:remoto", 10213)
        assertTrue(r, r.startsWith("err"))
        assertTrue(sh.setprops().contains(listOf("setprop", "wrap.com.x", "")))
        assertTrue(sh.setprops().contains(listOf("setprop", "wrap.com.x:remoto", "")))
        assertTrue(reg.all().isEmpty())
    }

    @Test fun secondarySetpropFailureWarnsButLaunches() {
        var n = 0
        val sh = DaemonLogicTest.FakeShell { a ->
            when {
                a[0] == "pidof" -> ShellResult(0, if (n++ == 0) "" else "77\n")
                a[0] == "setprop" && a[1] == "wrap.com.x:r" && a[2].isNotEmpty() -> ShellResult(1, "x")
                a[0] == "cat" -> ShellResult(0, "0: @inspector.77\n")
                else -> happy(a)
            }
        }
        val reg = registry()
        assertEquals("ok 77 warn=com.x:r", dm(sh, reg).handle("launch com.x 0 procs=com.x:r", 10213))
        assertTrue(reg.all().isEmpty())
    }

    @Test fun procsTravelInLaunchLine() {
        assertEquals("launch com.x 1 procs=com.x:a,com.x:b", DaemonClient.launchLine("com.x", true, emptyList(), 1, null, listOf("com.x:a", "com.x:b")))
        assertEquals("launch com.x 0 exc=2 procs=com.x:a cfg=5 p.", DaemonClient.launchLine("com.x", false, listOf("p."), 2, 5, listOf("com.x:a")))
        assertEquals(5, InspectorDaemon.cfgLength("launch com.x 0 exc=2 procs=com.x:a cfg=5 p."))
        assertEquals(5, InspectorDaemon.cfgLength("launch com.x 0 procs=com.x:a cfg=5"))
        assertEquals(null, InspectorDaemon.cfgLength("launch com.x 0 procs=com.x:a p."))
    }

    @Test fun relaunchWithoutProcsLeavesNoSecondaryWrap() {
        val reg = registry()
        val sh = procShell(mapOf("com.x" to "77\n"), "0: @inspector.77\n", launchBefore = "")
        dm(sh, reg).handle("launch com.x 0 procs=com.x:remoto", 10213)
        assertEquals(setOf("wrap.com.x:remoto"), reg.all().keys)
        val sh2 = procShell(mapOf("com.x" to "78\n"), "0: @inspector.78\n", launchBefore = "")
        assertEquals("ok 78", dm(sh2, reg).handle("launch com.x 0", 10213))
        assertTrue(reg.all().isEmpty())
        assertTrue(sh2.setprops().contains(listOf("setprop", "wrap.com.x:remoto", "")))
    }

    @Test fun sweepIgnoresSocketOfProcessThatPredatesTheLaunch() {
        val reg = registry(); val clock = Clock()
        var remoto = "55\n"
        var unix = "0: @inspector.55\n1: @inspector.77\n"
        var firstMain = true
        val sh = DaemonLogicTest.FakeShell { a ->
            when {
                a[0] == "pidof" && a[1] == "com.x" -> ShellResult(0, if (firstMain) { firstMain = false; "" } else "77\n")
                a[0] == "pidof" -> ShellResult(0, remoto)
                a[0] == "cat" -> ShellResult(0, unix)
                else -> happy(a)
            }
        }
        val d = dm(sh, reg, clock)
        assertEquals("ok 77", d.handle("launch com.x 0 procs=com.x:remoto", 10213))
        // el force-stop va antes del setprop del secundario
        val cmds = sh.cmds
        val stop = cmds.indexOfFirst { it[0] == "am" && it[1] == "force-stop" }
        val set = cmds.indexOfFirst { it[0] == "setprop" && it[1] == "wrap.com.x:remoto" && it[2].isNotEmpty() }
        assertTrue(stop in 0 until set)
        d.sweep()
        assertEquals(setOf("wrap.com.x:remoto"), reg.all().keys)  // el socket viejo (55) no cuenta
        remoto = "55 90\n"
        unix += "2: @inspector.90\n"
        d.sweep()
        assertTrue(reg.all().isEmpty())  // el proceso nuevo ya abrió su agente
    }

    @Test fun stopClearsChosenAbsoluteProcessToo() {
        val reg = registry()
        val sh = procShell(mapOf("com.x" to "77\n"), "0: @inspector.77\n", launchBefore = "")
        val d = dm(sh, reg)
        d.handle("launch com.x 0 procs=com.x.svc", 10213)
        assertEquals(setOf("wrap.com.x.svc"), reg.all().keys)
        d.handle("stop com.x", 10213)
        assertTrue(reg.all().isEmpty())
    }
}
