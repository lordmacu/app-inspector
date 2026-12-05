package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.store.ConfigText
import java.io.File

/** Puntos de parada pre-armados por app: un archivo de texto por paquete, uno por línea (campos con tab, con escapes). */
object BpConfigStore {
    const val MAX = 64

    private fun file(dir: File, pkg: String) = File(dir, "bp-" + pkg.replace(Regex("[^A-Za-z0-9_.]"), "_") + ".txt")

    fun load(dir: File, pkg: String): List<BpConfig> {
        val f = file(dir, pkg).takeIf { it.isFile } ?: return emptyList()
        return f.readLines().mapNotNull { parse(it) }.associateBy { it.key }.values.take(MAX)
    }

    /** Guarda como mucho [MAX] (sin repetir método+firma+línea, gana la última); devuelve cuántas quedaron fuera por el tope. */
    @Synchronized
    fun save(dir: File, pkg: String, list: List<BpConfig>): Int {
        val uniq = list.associateBy { it.key }.values.toList()
        ConfigText.writeAtomic(file(dir, pkg), uniq.take(MAX).joinToString("") { format(it) + "\n" })
        return (uniq.size - MAX).coerceAtLeast(0)
    }

    private fun format(c: BpConfig) = listOf(
        ConfigText.esc(c.method), ConfigText.esc(c.sig ?: ""), c.line, c.once, c.main, c.timeoutS, ConfigText.esc(c.cond),
    ).joinToString("\t")

    private fun parse(line: String): BpConfig? {
        val p = line.split('\t')
        if (p.size != 7) return null
        return try {
            BpConfig(ConfigText.unesc(p[0]), ConfigText.unesc(p[1]).ifEmpty { null }, p[2].toInt(), p[3].toBooleanStrict(),
                p[4].toBooleanStrict(), p[5].toInt(), ConfigText.unesc(p[6])).clamped()
        } catch (_: IllegalArgumentException) { null }  // línea dañada: se salta
    }
}
