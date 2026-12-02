package com.lordmacu.inspector.intervene

/** Espejo línea a línea de agent/src/urlpattern.cpp (el contrato es C++; casos en agent/test/data/urlpatterns.txt). */
object UrlPattern {
    /** Una URL más larga no coincide con nada (kMaxMatchUrl de urlpattern.h). Excepción: una autoridad final que termina en asterisco toma también la ruta. */
    const val MAX_MATCH_URL = 8 * 1024

    private fun authEnd(s: String, from: Int) = s.indexOfAny(charArrayOf('/', '?', '#'), from).let { if (it < 0) s.length else it }

    /** ":puerto" numérico al final (tras el ']' de un IPv6, si lo hay). */
    private fun hasPort(h: String): Boolean {
        val c = h.lastIndexOf(':')
        if (c < 0 || c + 1 >= h.length) return false
        if (h.lastIndexOf(']') > c) return false
        return (c + 1 until h.length).all { h[it] in '0'..'9' }
    }

    private fun stripPort(h: String) = if (hasPort(h)) h.substring(0, h.lastIndexOf(':')) else h

    /** Con "://" en el patrón, el `*` de la autoridad (hasta '/', '?' o '#') no cruza a la ruta: se compara por separado. */
    fun matches(pattern: String, url: String): Boolean {
        if (url.length > MAX_MATCH_URL) return false // acota el costo del glob: jamás una respuesta falsa por una URL enorme
        val sch = pattern.indexOf("://")
        val hs = url.indexOf("://")
        if (sch < 0) {
            var from = 0
            var to = 0
            if (hs >= 0) { from = hs + 3; to = authEnd(url, from) }
            return glob(pattern, url, from, to)
        }
        if (hs < 0 || !glob(pattern.substring(0, sch), url.substring(0, hs), 0, 0)) return false
        val pa = sch + 3
        val pe = authEnd(pattern, pa)
        val ua = hs + 3
        val ue = authEnd(url, ua)
        val uauth = url.substring(ua, ue)
        if (!glob(pattern.substring(pa, pe), uauth, 0, uauth.length)) return false
        if (pe == pattern.length && pe > pa && pattern[pe - 1] == '*') return true // "https://*": el último '*' también toma la ruta
        return glob(pattern.substring(pe), url.substring(ue), 0, 0)
    }

    private fun lower(c: Char) = if (c in 'A'..'Z') c + 32 else c

    /** `*` = cualquier secuencia; sin distinguir mayúsculas solo dentro de [ciFrom, ciTo) del texto. */
    private fun glob(pat: String, text: String, ciFrom: Int, ciTo: Int): Boolean {
        var p = 0
        var t = 0
        var star = -1
        var mark = 0
        fun eq(pc: Char, ti: Int) = pc == text[ti] || (ti in ciFrom until ciTo && lower(pc) == lower(text[ti]))
        while (t < text.length) {
            if (p < pat.length && pat[p] == '*') { star = p++; mark = t }
            else if (p < pat.length && eq(pat[p], t)) { p++; t++ }
            else if (star >= 0) { p = star + 1; t = ++mark }
            else return false
        }
        while (p < pat.length && pat[p] == '*') p++
        return p == pat.length
    }

    /** Exacto en la autoridad; si falta el puerto en un lado se compara solo el host. */
    fun mayMatchHost(pattern: String, hostPort: String): Boolean {
        val sch = pattern.indexOf("://")
        if (sch < 0) {
            val star = pattern.indexOf('*')
            if (star < 0) return false
            val lit = pattern.substring(0, star)
            for (s in arrayOf("https://", "http://")) {
                if (lit.length <= s.length && glob(lit, s.substring(0, lit.length), 0, s.length)) return true
            }
            return false
        }
        val sc = pattern.substring(0, sch)
        if (!glob(sc, "https", 0, 0) && !glob(sc, "http", 0, 0)) return false
        val auth = pattern.substring(sch + 3, authEnd(pattern, sch + 3))
        fun m(a: String, h: String) = glob(a, h, 0, h.length)
        if (hasPort(auth) && hasPort(hostPort)) return m(auth, hostPort)
        return m(stripPort(auth), stripPort(hostPort)) || m(auth, hostPort)
    }
}
