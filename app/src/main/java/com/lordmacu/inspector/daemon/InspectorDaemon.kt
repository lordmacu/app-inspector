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
                a[0] == "launch" && a.size >= 3 && a[2] in listOf("0", "1") -> {
                    // Opcional tras el trace: exc=0|1|2 (modo de excepciones del agente).
                    val excTok = a.getOrNull(3)?.takeIf { it.startsWith("exc=") }
                    val exc = if (excTok == null) AgentOptions.DEFAULT_EXC else excTok.removePrefix("exc=").toIntOrNull() ?: -1
                    val include = a.drop(if (excTok == null) 3 else 4)
                    when {
                        !AgentOptions.validExc(exc) -> "err bad-exc"
                        !AgentOptions.validInclude(include) -> "err bad-include"
                        else -> launch(a[1], a[2] == "1", include, exc)
                    }
                }
                a[0] == "stop" && a.size == 2 -> stop(a[1])
                a[0] == "status" && a.size == 1 -> "ok " + registry.all().sorted().joinToString(",")
                else -> "err bad-command"
            }
        } catch (e: Exception) {
            "err ${e.javaClass.simpleName}: ${e.message}".replace('\n', ' ')
        }
    }

    fun cleanupStale() = cleanupStale(shell, registry)

    private fun clearWrap(pkg: String) = clearWrap(shell, registry, pkg)

    private fun stop(pkg: String): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        clearWrap(pkg)
        shell.run("am", "force-stop", pkg)
        return "ok"
    }

    private fun launch(pkg: String, trace: Boolean, include: List<String>, exc: Int): String {
        if (!PackageGuard.isValidName(pkg)) return "err bad-package"
        if (shell.run("pm", "path", pkg).let { it.code != 0 || !it.out.contains("package:") }) return "err not-installed"
        if (pkg !in allowlist()) return "err not-enabled"
        val agentPath = stageAgent() ?: return "err no-agent-path"
        val script = "$scriptDir/wrap-$pkg.sh"
        val cfgCopy = "$scriptDir/launch-$pkg.cfg"
        try {
            val cfg = takeLaunchCfg(pkg, cfgCopy)
            val note = if (cfg == "") " cfg-ignored" else ""
            writeFile(script, WrapScript.build(agentPath, AgentOptions(inspectorUid, pkg, trace, include, exc, cfg?.ifEmpty { null })))
            shell.run("chmod", "755", script)
            registry.add(pkg)
            // setprop falla p. ej. si el valor pasa de 91 caracteres (PROP_VALUE_MAX): sin wrap no hay agente.
            if (shell.run("setprop", "wrap.$pkg", script).code != 0) return "err setprop"
            val previous = pids(pkg)  // un pid viejo que sigue vivo un instante tras force-stop no cuenta
            shell.run("am", "force-stop", pkg)
            val comp = launcher(pkg) ?: return "err no-launcher"
            val st = shell.run("am", "start", "-n", comp)
            if (st.code != 0 || st.out.contains("Error")) return "err am-start ${st.out.trim().take(120)}".replace('\n', ' ')
            val deadline = System.currentTimeMillis() + agentWaitMs
            var round = 0
            while (true) {
                val pid = pids(pkg).firstOrNull { it !in previous } ?: 0
                if (pid > 0) {
                    if (hasAgentSocket(shell.run("cat", "/proc/net/unix").out, pid)) return "ok $pid$note"
                    // El agente deja "inactivo: motivo=..." en logcat cuando no se activa (cmdline, jvmti, ...).
                    if (round % 4 == 0) inactiveReason(pid)?.let { return "err agent-inactive $pid $it" }
                }
                if (System.currentTimeMillis() >= deadline) return if (pid > 0) "err agent-no-socket $pid" else "err agent-timeout"
                round++
                Thread.sleep(500)
            }
        } finally {
            clearWrap(pkg)
            shell.run("rm", "-f", cfgCopy)
        }
    }

    /**
     * Archivo de arranque que dejó el Inspector (`files/launch/<pkg>.cfg`, carpeta del uid del Inspector): se devuelve la
     * ruta de su copia 644 (la lee la app) en [copy]; "" si se ignoró (no es archivo regular —symlink, FIFO, dispositivo,
     * carpeta— o pesa más de [MAX_CFG_BYTES]); null si no hay. Primero `mv` a `<copy>.in`, en la carpeta de root:
     * rename(2) no sigue symlinks y consume el original de un paso (un cfg viejo no se aplica a un `launch` posterior
     * hecho sin el Inspector); recién ahí se mira qué es, sin ventana para cambiarlo, y nunca se lee un FIFO.
     */
    private fun takeLaunchCfg(pkg: String, copy: String): String? {
        val src = "$DATA_DIR/files/launch/$pkg.cfg"
        val inbox = "$copy.in"
        shell.run("rm", "-rf", inbox)
        if (shell.run("mv", "-f", src, inbox).code != 0) return null
        try {
            val regular = shell.run("test", "-f", inbox).code == 0 && shell.run("test", "-L", inbox).code != 0
            val size = if (regular) shell.run("stat", "-c", "%s", inbox).takeIf { it.code == 0 }?.out?.trim()?.toLongOrNull() else null
            val ok = size != null && size <= MAX_CFG_BYTES &&
                shell.run("cp", inbox, copy).code == 0 && shell.run("chmod", "644", copy).code == 0
            return if (ok) copy else ""
        } finally {
            shell.run("rm", "-rf", inbox)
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

    private fun pids(pkg: String): List<Int> =
        shell.run("pidof", pkg).out.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.filter { it > 0 }

    private fun inactiveReason(pid: Int): String? =
        INACTIVE.find(shell.run("logcat", "-d", "--pid=$pid", "-s", "inspector:I").out)?.groupValues?.get(1)

    private fun launcher(pkg: String): String? =
        shell.run("cmd", "package", "resolve-activity", "--brief", "-c", "android.intent.category.LAUNCHER", pkg)
            .out.lines().map { it.trim() }.lastOrNull { it.contains('/') }

    companion object {
        const val SCRIPT_DIR = "/data/local/tmp/inspectord"
        const val DATA_DIR = "/data/data/com.lordmacu.inspector"
        /** Tope del archivo de arranque (el agente lee a lo sumo esto: agent/src/launchcfg.h kLaunchMaxBytes). */
        const val MAX_CFG_BYTES = 256 * 1024L
        private val INACTIVE = Regex("inactivo: motivo=(\\S+)")

        /** La línea de /proc/net/unix termina en el nombre: "@inspector.12" no debe coincidir con "@inspector.123". */
        fun hasAgentSocket(procNetUnix: String, pid: Int): Boolean =
            Regex("@inspector\\.$pid$", RegexOption.MULTILINE).containsMatchIn(procNetUnix)

        /** Limpia los wrap.<pkg> que quedaron de una ejecución anterior. No depende de nada más del daemon. */
        fun cleanupStale(shell: Shell, registry: WrapRegistry) {
            for (pkg in registry.all()) if (PackageGuard.isValidName(pkg)) clearWrap(shell, registry, pkg)
        }

        /** Solo se olvida el paquete si setprop funcionó: si no, el próximo arranque lo vuelve a intentar. */
        private fun clearWrap(shell: Shell, registry: WrapRegistry, pkg: String) {
            if (shell.run("setprop", "wrap.$pkg", "").code == 0) registry.remove(pkg)
        }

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
            val registry = WrapRegistry(File("$SCRIPT_DIR/wraps.txt"))
            cleanupStale(RealShell, registry)  // antes de todo lo que puede fallar (stat del uid, socket)
            val uid = RealShell.run("stat", "-c", "%u", DATA_DIR).out.trim().toIntOrNull()
                ?: error("no pude leer el uid de $DATA_DIR (¿Inspector instalado?)")
            val allow = {
                File("$DATA_DIR/files/enabled-apps.txt").takeIf { it.exists() }
                    ?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
            }
            val d = InspectorDaemon(RealShell, registry, allow, uid)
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
