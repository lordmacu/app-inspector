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

    private fun write(pkg: String, o: JSONObject) {
        try { dir.mkdirs(); file(pkg).writeText(o.toString()) } catch (_: Exception) { }
    }

    /** Patrones vigentes (`net capture-rule`) de [pkg]. */
    fun rules(pkg: String): List<String> {
        val a = read(pkg).optJSONArray("rules") ?: return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }

    /** Añade un patrón (idempotente). */
    fun addRule(pkg: String, pattern: String) {
        if (pattern.isBlank()) return
        val o = read(pkg)
        val cur = rules(pkg)
        if (pattern in cur) return
        o.put("rules", JSONArray(cur + pattern))
        write(pkg, o)
    }

    /** Quita un patrón exacto, o todos si [pattern] es null. Devuelve cuántos quedaron. */
    fun clearRule(pkg: String, pattern: String?): Int {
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
    fun setPin(pkg: String, sid: Long, id: Long, on: Boolean) {
        val o = read(pkg)
        val pins = o.optJSONObject("pins") ?: JSONObject()
        val cur = pins(pkg, sid).toMutableSet()
        if (on) cur += id else cur -= id
        pins.put(sid.toString(), JSONArray(cur.sorted()))
        o.put("pins", pins)
        write(pkg, o)
    }

    /** ¿La URL casa alguna regla de [pkg]? (Lee el archivo; para muchas filas, usa [rules] una vez y [ruleMatches].) */
    fun matches(pkg: String, url: String): Boolean = rules(pkg).any { ruleMatches(it, url) }

    /** ¿La URL casa este patrón? Subcadena (sin mayúsculas) o glob si trae `*`. */
    fun ruleMatches(pattern: String, url: String): Boolean {
        if (!pattern.contains('*')) return url.contains(pattern, ignoreCase = true)
        val rx = pattern.split('*').joinToString(".*") { Regex.escape(it) }
        return Regex(rx, RegexOption.IGNORE_CASE).containsMatchIn(url)
    }
}
