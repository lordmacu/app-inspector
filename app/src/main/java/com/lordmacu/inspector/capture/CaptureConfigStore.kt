package com.lordmacu.inspector.capture

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Configuración de captura por app: un archivo de texto por paquete, una configuración por línea (campos separados por tab). */
object CaptureConfigStore {
    private const val MAX = 32

    private fun file(dir: File, pkg: String) = File(dir, "capture-" + pkg.replace(Regex("[^A-Za-z0-9_.]"), "_") + ".txt")

    fun load(dir: File, pkg: String): List<CaptureConfig> {
        val f = file(dir, pkg).takeIf { it.isFile } ?: return emptyList()
        return f.readLines().mapNotNull { parse(it) }.take(MAX)
    }

    fun save(dir: File, pkg: String, list: List<CaptureConfig>) {
        dir.mkdirs()
        val f = file(dir, pkg); val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(list.take(MAX).joinToString("") { format(it) + "\n" })
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun format(c: CaptureConfig) = listOf(
        c.realClass, c.realMethod, c.realSig ?: "", c.depth, c.copyThis, c.copyArgs, c.copyRet,
        c.perSec, c.burst, c.nodes, c.bytes, c.ms, c.on,
    ).joinToString("\t")

    private fun parse(line: String): CaptureConfig? {
        val p = line.split('\t')
        if (p.size != 13) return null
        return try {
            CaptureConfig(p[0], p[1], p[2].ifEmpty { null }, p[3].toInt(), p[4].toBooleanStrict(), p[5].toBooleanStrict(), p[6].toBooleanStrict(),
                p[7].toInt(), p[8].toInt(), p[9].toInt(), p[10].toInt(), p[11].toInt(), p[12].toBooleanStrict())
        } catch (_: IllegalArgumentException) { null } // línea dañada: se salta
    }
}
