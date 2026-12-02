package com.lordmacu.inspector.intervene

/** `*` = cualquier secuencia (también vacía); comparación completa; esquema y host sin distinguir mayúsculas. Espejo de urlpattern.cpp. */
object UrlPattern {
    fun matches(pattern: String, url: String): Boolean = glob(foldAuthority(pattern), foldAuthority(url))

    /** Baja a minúsculas `esquema://host[:puerto]` (hasta la primera `/` tras `://`), si el texto lo tiene literal. */
    private fun foldAuthority(s: String): String {
        val i = s.indexOf("://")
        if (i < 0 || s.substring(0, i).contains('*')) return s
        val e = s.indexOf('/', i + 3).let { if (it < 0) s.length else it }
        return s.substring(0, e).lowercase() + s.substring(e)
    }

    private fun glob(p: String, t: String): Boolean {
        var pi = 0
        var ti = 0
        var star = -1
        var mark = 0
        while (ti < t.length) {
            if (pi < p.length && p[pi] == '*') { star = pi++; mark = ti }
            else if (pi < p.length && p[pi] == t[ti]) { pi++; ti++ }
            else if (star >= 0) { pi = star + 1; ti = ++mark }
            else return false
        }
        while (pi < p.length && p[pi] == '*') pi++
        return pi == p.length
    }

    /** ¿Algún URL con ese `host[:puerto]` podría coincidir? Conservador: sin esquema literal en el patrón, sí. */
    fun mayMatchHost(pattern: String, hostPort: String): Boolean {
        val i = pattern.indexOf("://")
        if (i < 0 || pattern.substring(0, i).contains('*')) return true
        val e = pattern.indexOf('/', i + 3).let { if (it < 0) pattern.length else it }
        val auth = pattern.substring(i + 3, e).lowercase()
        val hp = hostPort.lowercase()
        val port = Regex(":[0-9]+$")
        // Con puerto en ambos se compara completo; si falta en alguno, solo el host.
        return if (port.containsMatchIn(auth) && port.containsMatchIn(hp)) glob(auth, hp)
        else glob(auth.replace(port, ""), hp.replace(port, ""))
    }
}
