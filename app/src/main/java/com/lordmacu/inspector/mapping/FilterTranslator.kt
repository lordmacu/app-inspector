package com.lordmacu.inspector.mapping

import com.lordmacu.inspector.store.FilterSet

/** [collapsed] = no cupo con clases sueltas y se mandaron paquetes enteros (puede incluir de más): hay que avisarlo. */
data class Translated(val filters: FilterSet, val collapsed: Boolean)

/**
 * Filtros reales → ofuscados (spec 8e.5). Cada prefijo real (`a.b.`) se conserva y se agregan: el paquete ofuscado
 * (`x.y.`) si TODAS las clases de ese paquete caen en el prefijo; si no, las clases sueltas (`x.y.C;`, el `Filter`
 * del agente las compara exactas). Un ítem terminado en `;` es una clase exacta.
 */
object FilterTranslator {
    fun toAgent(f: FilterSet, d: Deobfuscator?, maxBytes: Int = 48 * 1024): Translated {
        if (d == null) return Translated(f, false)
        val inc = Side(f.include, d); val exc = Side(f.exclude, d)
        fun build(level: Int): FilterSet {
            val i = inc.build(level)
            val inSet = i.toHashSet()
            // el Filter del agente da el empate al exclude: un paquete incluido no se excluye (los ítems reales del usuario sí se respetan)
            val e = exc.build(level).filter { it !in inSet || it in exc.real }
            return FilterSet(i, e)
        }
        fun size(s: FilterSet) = FRAME + bytes(s.include) + bytes(s.exclude)
        val precise = build(-1)
        if (size(precise) <= maxBytes) return Translated(precise, false)
        var best = build(0); var bestSize = size(best); var level = 1
        while (bestSize > maxBytes && level <= MAX_LEVEL) { // se queda con el más chico; corta si un nivel ya no reduce
            val c = build(level); val cs = size(c)
            if (cs >= bestSize) break
            best = c; bestSize = cs; level++
        }
        return Translated(if (bestSize <= maxBytes) best else fit(best, inc.real.size, exc.real.size, maxBytes), true)
    }

    private const val MAX_LEVEL = 8
    private const val FRAME = 5 // cabecera de la trama de Commands.filters (largo + tipo)

    private fun itemBytes(s: String) = 4 + s.toByteArray(Charsets.UTF_8).size

    /** Mismo tamaño que `Commands.filters`: 2 + (4 + bytes) por ítem, en cada lista. */
    private fun bytes(l: List<String>) = 2 + l.sumOf { itemBytes(it) }

    /** Último recurso: quita ítems traducidos del final (total acumulado, O(n)); los prefijos reales se conservan. */
    private fun fit(s: FilterSet, ri: Int, re: Int, max: Int): FilterSet {
        var na = s.include.size; var nb = s.exclude.size
        var total = FRAME + bytes(s.include) + bytes(s.exclude)
        while (total > max && (na > ri || nb > re)) {
            if (na - ri >= nb - re) total -= itemBytes(s.include[--na]) else total -= itemBytes(s.exclude[--nb])
        }
        return FilterSet(s.include.subList(0, na).toList(), s.exclude.subList(0, nb).toList())
    }

    private class Side(items: List<String>, val d: Deobfuscator) {
        val real: List<String> = items
        /** Por ítem: clases ofuscadas que caen en él (pares con nombre real). */
        private val hits: List<List<String>>
        private val exact: List<String?>

        init {
            val prefixes = items.map { if (it.endsWith(";")) null else it }
            exact = items.map { if (it.endsWith(";")) d.classByReal(it.dropLast(1))?.let { o -> "$o;" } else null }
            val h = items.map { ArrayList<String>() }
            if (prefixes.any { it != null }) d.forEachClass { r, o ->
                for (k in prefixes.indices) { val p = prefixes[k]; if (p != null && r.startsWith(p)) h[k].add(o) }
            }
            hits = h
        }

        fun build(level: Int): List<String> {
            val out = LinkedHashSet<String>(real)
            for (k in real.indices) {
                exact[k]?.let { out.add(it) }
                val prefix = real[k]
                val obf = hits[k]
                if (obf.isEmpty()) continue
                if (level < 0) {
                    val under = HashMap<String, Int>()
                    for (o in obf) forEachAncestor(o) { under.merge(it, 1, Int::plus) }
                    for (o in obf) {
                        if (o.startsWith(prefix)) continue // ya lo cubre el prefijo real
                        var done = false
                        forEachAncestor(o, shortestFirst = true) { p ->
                            if (!done && under[p] == d.obfTotals[p]) { out.add("$p."); done = true }
                        }
                        if (!done) out.add("$o;")
                    }
                } else for (o in obf) {
                    if (o.startsWith(prefix)) continue
                    var p = o.substringBeforeLast('.', "")
                    repeat(level) { p = p.substringBeforeLast('.', "") }
                    out.add(if (p.isEmpty()) "$o;" else "$p.")
                }
            }
            return out.toList()
        }

        private fun forEachAncestor(name: String, shortestFirst: Boolean = false, f: (String) -> Unit) {
            val list = ArrayList<String>(); var dot = name.lastIndexOf('.')
            while (dot > 0) { val p = name.substring(0, dot); list.add(p); dot = p.lastIndexOf('.') }
            if (shortestFirst) list.reverse()
            list.forEach(f)
        }
    }
}
