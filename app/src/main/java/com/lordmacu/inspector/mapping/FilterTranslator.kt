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
        val decide = { r: String -> decision(r, f) }
        val inc = Side(f.include, d, INCLUDE, decide); val exc = Side(f.exclude, d, EXCLUDE, decide)
        fun build(level: Int): FilterSet {
            val i = inc.build(level); val e = exc.build(level)
            if (level < 0) return FilterSet(i, e) // preciso: cada paquete emitido es homogéneo, no hay choques
            // colapsado: si un paquete queda en ambos lados el agente da el empate al exclude; se prefiere incluir de más (ya se avisa)
            val inSet = i.toHashSet()
            return FilterSet(i, e.filter { it !in inSet || it in exc.real })
        }
        fun size(s: FilterSet) = FRAME + bytes(s.include) + bytes(s.exclude)
        val precise = build(-1)
        if (size(precise) <= maxBytes) return Translated(precise, false)
        var best = precise; var bestSize = size(precise); var prev = Int.MAX_VALUE
        for (level in 0..MAX_LEVEL) { // el preciso compite; se corta cuando un nivel crece (los empates siguen)
            val c = build(level); val cs = size(c)
            if (cs > prev) break
            prev = cs
            if (cs < bestSize) { best = c; bestSize = cs }
            if (bestSize <= maxBytes) break
        }
        return Translated(if (bestSize <= maxBytes) best else fit(best, inc.real.size, exc.real.size, maxBytes), true)
    }

    private const val INCLUDE = 1
    private const val EXCLUDE = 2

    /** Decisión del `Filter` del agente con nombres reales: gana el prefijo más largo (clase exacta `x;` por encima); empate → exclude; 0 = ninguno. */
    private fun decision(real: String, f: FilterSet): Int {
        fun best(l: List<String>): Int {
            var b = -1
            for (p in l) {
                val m = if (p.endsWith(";")) (p.length == real.length + 1 && p.startsWith(real)) else real.startsWith(p)
                if (m) b = maxOf(b, if (p.endsWith(";")) Int.MAX_VALUE else p.length)
            }
            return b
        }
        val i = best(f.include); val e = best(f.exclude)
        return if (i < 0 && e < 0) 0 else if (i > e) INCLUDE else EXCLUDE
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

    /** Las clases cuya decisión (con nombres reales) pertenece a este lado; así los paquetes emitidos son homogéneos. */
    private class Side(items: List<String>, val d: Deobfuscator, side: Int, decide: (String) -> Int) {
        val real: List<String> = items
        private val hits = ArrayList<String>()  // ofuscado distinto del real: hay que emitirlo
        private val ident = ArrayList<String>() // ofuscado == real: ya lo cubre el ítem real, solo cuenta para la homogeneidad

        init {
            if (items.isNotEmpty()) d.forEachClass { r, o -> if (decide(r) == side) (if (o == r) ident else hits).add(o) }
        }

        fun build(level: Int): List<String> {
            val out = LinkedHashSet<String>(real)
            if (level < 0) {
                val under = HashMap<String, Int>()
                for (o in hits) forEachAncestor(o) { under.merge(it, 1, Int::plus) }
                for (o in ident) forEachAncestor(o) { under.merge(it, 1, Int::plus) }
                for (o in hits) {
                    var done = false
                    forEachAncestor(o, shortestFirst = true) { p ->
                        if (!done && under[p] == d.obfTotals[p]) { out.add("$p."); done = true }
                    }
                    if (!done) out.add("$o;")
                }
            } else for (o in hits) {
                var p = o.substringBeforeLast('.', "")
                repeat(level) { p = p.substringBeforeLast('.', "") }
                out.add(if (p.isEmpty()) "$o;" else "$p.")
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
