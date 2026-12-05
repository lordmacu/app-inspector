package com.lordmacu.inspector.query

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Retención de red: patrones de URL a conservar (`net capture-rule`) y peticiones fijadas por id (`net pin`), por app.
 * Persistido en un archivo JSON por paquete (`netkeep/<pkg>.json`) para que sobreviva entre consultas del Inspector.
 * Un patrón casa por subcadena (sin distinguir mayúsculas); si trae `*`, casa como glob. Las filas que casan una regla
 * o están fijadas no se evictan de la ventana del reensamblado y `net-get` las devuelve sin recortar el cuerpo.
 *
 * Nunca lanza: un archivo corrupto o ilegible se trata como vacío (best-effort, igual que el resto de consultas).
 */
class NetKeep(private val dir: File) {
    private fun file(pkg: String) = File(dir, "${pkg.replace('/', '_')}.json")

    private fun read(pkg: String): JSONObject = try {
        val f = file(pkg)
        if (f.isFile) JSONObject(f.readText()) else JSONObject()
    } catch (_: Exception) { JSONObject() }

    // Temporal + move atómico (como StateConfigStore.save): un lector nunca ve el archivo a medio escribir y lo toma por vacío.
    private fun write(pkg: String, o: JSONObject) {
        try {
            dir.mkdirs()
            val f = file(pkg); val tmp = File.createTempFile(f.name, ".tmp", dir)
            try {
                tmp.writeText(o.toString())
                try { java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                catch (_: java.nio.file.AtomicMoveNotSupportedException) { java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            } finally { tmp.delete() }
        } catch (_: Exception) { }
    }

    /** Patrones vigentes (`net capture-rule`) de [pkg]. */
    fun rules(pkg: String): List<String> {
        val a = read(pkg).optJSONArray("rules") ?: return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }

    /** Añade un patrón (idempotente). */
    @Synchronized fun addRule(pkg: String, pattern: String) {
        if (pattern.isBlank()) return
        val o = read(pkg)
        val cur = rules(pkg)
        if (pattern in cur) return
        o.put("rules", JSONArray(cur + pattern))
        write(pkg, o)
    }

    /** Quita un patrón exacto, o todos si [pattern] es null. Devuelve cuántos quedaron. */
    @Synchronized fun clearRule(pkg: String, pattern: String?): Int {
        val o = read(pkg)
        val left = if (pattern == null) emptyList() else rules(pkg).filter { it != pattern }
        o.put("rules", JSONArray(left))
        write(pkg, o)
        return left.size
    }

    /** Ids fijados (`net pin`) de la sesión [sid] de [pkg]. */
    fun pins(pkg: String, sid: Long): Set<Long> {
        val a = read(pkg).optJSONObject("pins")?.optJSONArray(sid.toString()) ?: return emptySet()
        return (0 until a.length()).map { a.getLong(it) }.toSet()
    }

    /** Fija ([on] = true) o suelta un id de una sesión. */
    @Synchronized fun setPin(pkg: String, sid: Long, id: Long, on: Boolean) {
        val o = read(pkg)
        val pins = o.optJSONObject("pins") ?: JSONObject()
        val cur = pins(pkg, sid).toMutableSet()
        if (on) cur += id else cur -= id
        pins.put(sid.toString(), JSONArray(cur.sorted()))
        o.put("pins", pins)
        write(pkg, o)
    }

    /** ¿La URL casa alguna regla de [pkg]? (Lee el archivo; para muchas filas, usa [matcher] una vez.) */
    fun matches(pkg: String, url: String): Boolean = matcher(rules(pkg))(url)

    /** ¿La URL casa este patrón? Subcadena (sin mayúsculas) o glob si trae `*`. */
    fun ruleMatches(pattern: String, url: String): Boolean = matcher(listOf(pattern))(url)

    /** Compila las reglas una sola vez (los globs a Regex) y devuelve el predicado a reusar por fila. */
    fun matcher(patterns: List<String>): (String) -> Boolean {
        val tests = patterns.map { p ->
            if (!p.contains('*')) { u: String -> u.contains(p, ignoreCase = true) }
            else {
                val rx = Regex(p.split('*').joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
                ({ u: String -> rx.containsMatchIn(u) })
            }
        }
        return { u -> tests.any { it(u) } }
    }
}
