package com.lordmacu.inspector.state

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Una vigilancia: "com.x.Sesion.token" o "com.x.Sesion.*" (todos los campos de la clase). */
data class StateWatch(val target: String, val initial: Boolean = false) {
    val key: String get() = target
    val realClass: String get() = target.substringBeforeLast('.')
    val field: String get() = target.substringAfterLast('.')

    fun error(): String? =
        if (!target.contains('.') || realClass.isBlank() || field.isBlank() || target.any { it == '|' || it == ',' || it <= ' ' })
            "Escribe Clase.campo o Clase.* (nombre completo, p. ej. com.app.Sesion.token)"
        else null
}

/** [frameworks]: vigilar los contenedores estándar (StateFlow/LiveData/Compose); apagado por defecto. */
data class StateConfig(val watches: List<StateWatch> = emptyList(), val frameworks: Boolean = false)

/** Vigilancias por app: un archivo `state-<pkg>.txt`, una por línea (`field\t<target>\t<initial>`). */
object StateConfigStore {
    const val MAX = 32

    private fun file(dir: File, pkg: String) = File(dir, "state-" + pkg.replace(Regex("[^A-Za-z0-9_.]"), "_") + ".txt")

    fun load(dir: File, pkg: String): StateConfig {
        val f = file(dir, pkg).takeIf { it.isFile } ?: return StateConfig()
        val lines = f.readLines()
        return StateConfig(lines.mapNotNull { parse(it) }.associateBy { it.key }.values.take(MAX), lines.any { it == "frameworks\ttrue" })
    }

    /** Guarda como mucho [MAX] (sin repetir, gana la última); devuelve cuántas quedaron fuera por el tope. */
    @Synchronized
    fun save(dir: File, pkg: String, c: StateConfig): Int {
        dir.mkdirs()
        val uniq = c.watches.associateBy { it.key }.values.toList()
        val f = file(dir, pkg); val tmp = File.createTempFile(f.name, ".tmp", dir)
        tmp.writeText((if (c.frameworks) "frameworks\ttrue\n" else "") + uniq.take(MAX).joinToString("") { "field\t${esc(it.target)}\t${it.initial}\n" })
        try { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        return (uniq.size - MAX).coerceAtLeast(0)
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unesc(s: String): String {
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                sb.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> s[i + 1] }); i += 2
            } else { sb.append(ch); i++ }
        }
        return sb.toString()
    }

    private fun parse(line: String): StateWatch? {
        val p = line.split('\t')
        if (p.size != 3 || p[0] != "field") return null
        val initial = p[2].toBooleanStrictOrNull() ?: return null // línea dañada: se salta
        return StateWatch(unesc(p[1]), initial)
    }
}
