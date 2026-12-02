package com.lordmacu.inspector.intervene

/** Espejo línea a línea de agent/src/urlpattern.cpp (el contrato es C++; casos en agent/test/data/urlpatterns.txt). */
object UrlPattern {
    fun matches(pattern: String, url: String): Boolean {
        val hs = url.indexOf("://")
        var from = 0
        var to = 0
        if (hs >= 0) {
            from = hs + 3
            to = url.indexOfAny(charArrayOf('/', '?', '#'), from).let { if (it < 0) url.length else it }
        }
        return glob(pattern, url, from, to)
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

    fun mayMatchHost(pattern: String, hostPort: String): Boolean {
        val star = pattern.indexOf('*')
        val sch = pattern.indexOf("://")
        if (sch < 0 || (star >= 0 && star < sch)) {
            if (star < 0) return false
            val lit = pattern.substring(0, star)
            for (s in arrayOf("https://", "http://")) {
                if (lit.length <= s.length && glob(lit, s.substring(0, lit.length), 0, s.length)) return true
            }
            return false
        }
        val rest = pattern.substring(sch + 3)
        val auth = rest.substring(0, rest.indexOf('/').let { if (it < 0) rest.length else it })
        val host = hostPort.substring(0, hostPort.lastIndexOf(':').let { if (it < 0) hostPort.length else it })
        return glob(auth, hostPort, 0, hostPort.length) || glob(auth, host, 0, host.length)
    }
}
