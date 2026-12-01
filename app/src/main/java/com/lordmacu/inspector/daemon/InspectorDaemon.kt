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
    private val writeFile: (path: String, text: String) -> Unit = ::writeNew,
) {
    fun handle(line: String, peerUid: Int): String {
        if (peerUid != inspectorUid && peerUid != 0) return "err denied"
        val a = line.trim().split(Regex("\\s+"))
        return try {
            when {
                a[0] == "launch" && a.size >= 3 && a[2] in listOf("0", "1") ->
                    if (AgentOptions.validInclude(a.drop(3))) launch(a[1], a[2] == "1", a.drop(3)) else "err bad-include"
                a[0] == "stop" && a.size == 2 -> stop(a[1])
                a[0] == "status" && a.size == 1 -> "ok " + registry.all().sorted().joinToString(",")
                else -> "err bad-command"
            }
        } catch (e: Exception) {
            "err ${e.javaClass.simpleName}: ${e.message}".replace('\n', ' ')
        }
    }

    fun cleanupStale() {
        for (pkg in registry.all()) if (PackageGuard.isValidName(pkg)) clearWrap(pkg)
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

    private fun launch(pkg: String, trace: Boolean, include: List<String>): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        if (shell.run("pm", "path", pkg).let { it.code != 0 || !it.out.contains("package:") }) return "err not-installed"
        if (pkg !in allowlist()) return "err not-enabled"
        val agentPath = stageAgent() ?: return "err no-agent-path"
        val script = "$scriptDir/wrap-$pkg.sh"
        try {
            writeFile(script, WrapScript.build(agentPath, AgentOptions(inspectorUid, pkg, trace, include)))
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

        /** Borra y crea con CREATE_NEW: no sigue symlinks plantados. */
        fun writeNew(path: String, text: String) {
            val p = java.nio.file.Paths.get(path)
            java.nio.file.Files.deleteIfExists(p)
            java.nio.file.Files.newOutputStream(p, java.nio.file.StandardOpenOption.CREATE_NEW).use { it.write(text.toByteArray()) }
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
                try {
                    val peer = s.peerCredentials.uid
                    if (peer != uid && peer != 0) { s.close(); continue }
                    s.soTimeout = 5000
                    thread {
                        try {
                            val line = readBoundedLine(s.inputStream, 8192) ?: return@thread
                            val resp = d.handle(line, peer)
                            s.outputStream.write((resp + "\n").toByteArray()); s.outputStream.flush()
                        } catch (_: Throwable) {
                        } finally { runCatching { s.close() } }
                    }
                } catch (_: Throwable) { runCatching { s.close() } }
            }
        }
    }
}
