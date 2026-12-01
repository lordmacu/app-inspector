package com.lordmacu.inspector.daemon

import android.net.LocalServerSocket
import java.io.File
import kotlin.concurrent.thread

class InspectorDaemon(
    private val shell: Shell,
    private val registry: WrapRegistry,
    private val allowlist: () -> Set<String>,
    private val inspectorUid: Int,
    private val agentWaitMs: Long = 90_000,
    private val scriptDir: String = SCRIPT_DIR,
    private val writeFile: (path: String, text: String) -> Unit = { p, t ->
        File(p).apply { absoluteFile.parentFile?.mkdirs(); writeText(t) }
    },
) {
    fun handle(line: String, peerUid: Int): String {
        if (peerUid != inspectorUid && peerUid != 0) return "err denied"
        val a = line.trim().split(Regex("\\s+"))
        return try {
            when {
                a[0] == "launch" && a.size == 3 && a[2] in listOf("0", "1") -> launch(a[1], a[2] == "1")
                a[0] == "stop" && a.size == 2 -> stop(a[1])
                a[0] == "status" && a.size == 1 -> "ok " + registry.all().sorted().joinToString(",")
                else -> "err bad-command"
            }
        } catch (e: Exception) {
            "err ${e.javaClass.simpleName}: ${e.message}".replace('\n', ' ')
        }
    }

    fun cleanupStale() {
        for (pkg in registry.all()) clearWrap(pkg)
    }

    private fun clearWrap(pkg: String) {
        shell.run("setprop", "wrap.$pkg", "")
        registry.remove(pkg)
    }

    private fun stop(pkg: String): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        clearWrap(pkg)
        shell.run("am", "force-stop", pkg)
        return "ok"
    }

    private fun launch(pkg: String, trace: Boolean): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        if (shell.run("pm", "path", pkg).let { it.code != 0 || !it.out.contains("package:") }) return "err not-installed"
        if (pkg !in allowlist()) return "err not-enabled"
        val agentPath = agentPath() ?: return "err no-agent-path"
        val script = "$scriptDir/wrap-$pkg.sh"
        try {
            writeFile(script, WrapScript.build(agentPath, AgentOptions(inspectorUid, pkg, trace)))
            shell.run("chmod", "755", script)
            registry.add(pkg)
            shell.run("setprop", "wrap.$pkg", script)
            shell.run("am", "force-stop", pkg)
            val comp = launcher(pkg) ?: return "err no-launcher"
            val st = shell.run("am", "start", "-n", comp)
            if (st.code != 0 || st.out.contains("Error")) return "err am-start ${st.out.trim().take(120)}".replace('\n', ' ')
            val deadline = System.currentTimeMillis() + agentWaitMs
            while (true) {
                val pid = shell.run("pidof", pkg).out.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull() ?: 0
                if (pid > 0 && shell.run("cat", "/proc/net/unix").out.contains("@inspector.$pid")) return "ok $pid"
                if (System.currentTimeMillis() >= deadline) return "err agent-timeout $pid"
                Thread.sleep(500)
            }
        } finally {
            clearWrap(pkg)
        }
    }

    private fun agentPath(): String? {
        val apk = shell.run("pm", "path", "com.lordmacu.inspector").out.trim().removePrefix("package:")
        if (!apk.startsWith("/")) return null
        val abi = shell.run("getprop", "ro.product.cpu.abi").out.trim()
        // shortcut: ABI del dispositivo, no el de la app objetivo; revisar si hay apps 32-bit.
        val dir = if (abi.startsWith("arm64")) "arm64" else "x86_64"
        return apk.substringBeforeLast('/') + "/lib/$dir/libinspector.so"
    }

    private fun launcher(pkg: String): String? =
        shell.run("cmd", "package", "resolve-activity", "--brief", "-c", "android.intent.category.LAUNCHER", pkg)
            .out.lines().map { it.trim() }.lastOrNull { it.contains('/') }

    companion object {
        const val SCRIPT_DIR = "/data/local/tmp/inspectord"
        const val DATA_DIR = "/data/data/com.lordmacu.inspector"

        @JvmStatic
        fun main(args: Array<String>) {
            val uid = RealShell.run("stat", "-c", "%u", DATA_DIR).out.trim().toInt()
            val allow = {
                File("$DATA_DIR/files/enabled-apps.txt").takeIf { it.exists() }
                    ?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
            }
            val d = InspectorDaemon(RealShell, WrapRegistry(File("$SCRIPT_DIR/wraps.txt")), allow, uid)
            d.cleanupStale()
            val server = LocalServerSocket("inspectord")
            while (true) {
                val s = server.accept()
                thread {
                    try {
                        val line = s.inputStream.bufferedReader().readLine() ?: return@thread
                        val resp = d.handle(line, s.peerCredentials.uid)
                        s.outputStream.write((resp + "\n").toByteArray()); s.outputStream.flush()
                    } catch (_: Exception) {
                    } finally { s.close() }
                }
            }
        }
    }
}
