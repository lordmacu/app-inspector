package com.lordmacu.inspector.memory

import com.lordmacu.inspector.store.ConfigText
import java.io.File

/** Ganchos nativos pre-armados por app: un archivo de texto por paquete, uno por línea (campos con tab, con escapes). */
object NativeHookConfigStore {
    const val MAX = 8  // las 8 ranuras del agente (kNhookSlots)

    private fun file(dir: File, pkg: String) = File(dir, "nhook-" + pkg.replace(Regex("[^A-Za-z0-9_.]"), "_") + ".txt")

    fun load(dir: File, pkg: String): List<NativeHookConfig> {
        val f = file(dir, pkg).takeIf { it.isFile } ?: return emptyList()
        return f.readLines().mapNotNull { parse(it) }.associateBy { it.key }.values.take(MAX)
    }

    /** Guarda como mucho [MAX] (sin repetir módulo+loc, gana la última); devuelve cuántas quedaron fuera por el tope. */
    @Synchronized
    fun save(dir: File, pkg: String, list: List<NativeHookConfig>): Int {
        val uniq = list.associateBy { it.key }.values.toList()
        ConfigText.writeAtomic(file(dir, pkg), uniq.take(MAX).joinToString("") { format(it) + "\n" })
        return (uniq.size - MAX).coerceAtLeast(0)
    }

    private fun format(c: NativeHookConfig) = listOf(
        ConfigText.esc(c.module), ConfigText.esc(c.loc), ConfigText.esc(c.dump), c.hw, c.maxHits, c.all,
    ).joinToString("\t")

    private fun parse(line: String): NativeHookConfig? {
        val p = line.split('\t')
        if (p.size != 5 && p.size != 6) return null  // 6º campo (all) opcional: un store viejo de 5 sigue valiendo
        return try {
            NativeHookConfig(ConfigText.unesc(p[0]), ConfigText.unesc(p[1]), ConfigText.unesc(p[2]), p[3].toBooleanStrict(), p[4].toInt(),
                all = p.getOrNull(5)?.toBooleanStrict() ?: false).clamped()
        } catch (_: IllegalArgumentException) { null }  // línea dañada: se salta
    }
}
