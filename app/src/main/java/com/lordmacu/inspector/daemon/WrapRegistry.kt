package com.lordmacu.inspector.daemon

import java.io.File
import com.lordmacu.inspector.util.writeAtomically

/**
 * Propiedades `wrap.*` vivas. Una línea por propiedad: `wrap.<proceso>[ <venceMs>]` (sin vencimiento = principal).
 * El formato viejo (una línea = paquete) se lee como `wrap.<pkg>` sin vencimiento. Escritura atómica (atomicReplace con reintentos).
 */
class WrapRegistry(private val file: File) {
    @Synchronized fun add(prop: String, expiresAtMs: Long?) = save(all() + (prop to expiresAtMs))
    @Synchronized fun remove(prop: String) = save(all() - prop)
    @Synchronized fun all(): Map<String, Long?> {
        if (!file.exists()) return emptyMap()
        val out = LinkedHashMap<String, Long?>()
        for (l in file.readLines()) {
            val t = l.trim().split(' ')
            if (t.isEmpty() || t.size > 2) continue
            val prop = if (t[0].startsWith(PREFIX)) t[0] else if (PackageGuard.isValidName(t[0])) PREFIX + t[0] else continue
            if (!PackageGuard.isValidAnyProcess(prop.removePrefix(PREFIX))) continue
            val exp = if (t.size == 2) t[1].toLongOrNull() ?: continue else null
            out[prop] = exp
        }
        return out
    }
    /** Propiedades con vencimiento ya cumplido. */
    @Synchronized fun expired(nowMs: Long): List<String> = all().filter { (_, e) -> e != null && e <= nowMs }.keys.toList()

    private fun save(m: Map<String, Long?>) {
        writeAtomically(file, m.entries.joinToString("") { (p, e) -> p + (if (e == null) "" else " $e") + "\n" }.toByteArray())
    }

    companion object { const val PREFIX = "wrap." }
}
