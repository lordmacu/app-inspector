package com.lordmacu.inspector.capture

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Configuración de captura por app: un archivo de texto por paquete, una configuración por línea (campos separados por tab, con escapes). */
object CaptureConfigStore {
    const val MAX = 64  // = tope de armado por predicado (ruling B2); antes 32

    private fun file(dir: File, pkg: String) = File(dir, "capture-" + pkg.replace(Regex("[^A-Za-z0-9_.]"), "_") + ".txt")

    fun load(dir: File, pkg: String): List<CaptureConfig> {
        val f = file(dir, pkg).takeIf { it.isFile } ?: return emptyList()
        return f.readLines().mapNotNull { parse(it) }.associateBy { it.key }.values.take(MAX)
    }

    /** Guarda como mucho [MAX] (sin repetir clase+método+firma, gana la última); devuelve cuántas quedaron fuera por el tope. */
    @Synchronized
    fun save(dir: File, pkg: String, list: List<CaptureConfig>): Int {
        dir.mkdirs()
        val uniq = list.associateBy { it.key }.values.toList()
        val f = file(dir, pkg); val tmp = File.createTempFile(f.name, ".tmp", dir)
        tmp.writeText(uniq.take(MAX).joinToString("") { format(it) + "\n" })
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

    private fun format(c: CaptureConfig) = listOf(
        esc(c.realClass), esc(c.realMethod), esc(c.realSig ?: ""), c.depth, c.copyThis, c.copyArgs, c.copyRet,
        c.perSec, c.burst, c.nodes, c.bytes, c.ms, c.on,
    ).joinToString("\t") + if (c.predicate || !c.stack) "\t${c.predicate}" + if (c.stack) "" else "\tfalse" else ""  // campos 14 (predicado) y 15 (pila) solo si se apartan del defecto: los archivos viejos siguen leyéndose

    private fun parse(line: String): CaptureConfig? {
        val p = line.split('\t')
        if (p.size < 13 || p.size > 15) return null
        return try {
            CaptureConfig(unesc(p[0]), unesc(p[1]), unesc(p[2]).ifEmpty { null }, p[3].toInt(), p[4].toBooleanStrict(), p[5].toBooleanStrict(),
                p[6].toBooleanStrict(), p[7].toInt(), p[8].toInt(), p[9].toInt(), p[10].toInt(), p[11].toInt(), p[12].toBooleanStrict(), p.getOrNull(13)?.toBooleanStrict() ?: false, p.getOrNull(14)?.toBooleanStrict() ?: true).clamped()
        } catch (_: IllegalArgumentException) { null } // línea dañada: se salta
    }
}
