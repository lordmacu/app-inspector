package com.lordmacu.inspector.api

/** Un método de una clase de la app: [classSig]/[name]/[sig] como los conoce el agente (ofuscados); [realName] el nombre real. */
data class Candidate(val classSig: String, val name: String, val sig: String, val isStatic: Boolean, val realName: String)

/** Elige la sobrecarga: por cantidad de argumentos, luego por tipos JSON, luego estático/instancia; si queda duda, lo dice. */
object OverloadPicker {
    private fun label(c: Candidate) = c.realName + c.sig

    /** [cands] ya vienen filtrados por nombre. [args] null = no se sabe (solo se filtra por [sig] y [wantStatic]). */
    fun pick(cands: List<Candidate>, args: List<JsonValue>?, wantStatic: Boolean?, sig: String? = null): Candidate {
        if (cands.isEmpty()) throw ApiException("No hay ningún método con ese nombre")
        // el mismo método visto desde la clase y desde su superclase cuenta una vez (gana la primera, la más derivada)
        var list = cands.distinctBy { Triple(it.name, it.sig, it.isStatic) }
        if (sig != null) {
            list = list.filter { it.sig == sig }
            if (list.isEmpty()) throw ApiException("No hay una sobrecarga con la firma $sig (hay: ${cands.joinToString(", ") { label(it) }})")
        }
        if (args != null) {
            val byCount = list.filter { ArgParser.params(it.sig).size == args.size }
            if (byCount.isEmpty()) {
                throw ApiException("Ninguna sobrecarga acepta ${args.size} argumento(s) (hay: ${list.joinToString(", ") { label(it) }})")
            }
            val typed = byCount.filter { c -> ArgParser.params(c.sig).withIndex().all { (i, t) -> ArgParser.score(t, args[i]) > 0 } }
            if (typed.isEmpty()) {
                throw ApiException("Los argumentos no encajan con ninguna sobrecarga (hay: ${byCount.joinToString(", ") { label(it) }})")
            }
            list = typed
        }
        if (wantStatic != null) {
            val pref = list.filter { it.isStatic == wantStatic }
            if (pref.isEmpty()) {
                throw ApiException(
                    if (wantStatic) "${list.first().realName} es un método de instancia: indica el objeto con --on (#n o Clase@hash)"
                    else "${list.first().realName} es estático: no uses --on",
                )
            }
            list = pref
        }
        if (list.size == 1) return list[0]
        if (args != null) {
            fun total(c: Candidate) = ArgParser.params(c.sig).withIndex().sumOf { (i, t) -> ArgParser.score(t, args[i]) }
            val best = list.maxOf(::total)
            val top = list.filter { total(it) == best }
            if (top.size == 1) return top[0]
            list = top
        }
        throw ApiException("Hay varias sobrecargas: ${list.joinToString(", ") { label(it) }}; indica cuál con --sig")
    }
}
