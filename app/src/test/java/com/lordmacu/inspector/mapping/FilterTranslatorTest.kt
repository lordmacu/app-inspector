package com.lordmacu.inspector.mapping

import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.wire.Commands
import org.junit.Assert.*
import org.junit.Test

class FilterTranslatorTest {
    private fun inc(vararg p: String) = FilterSet(p.toList(), emptyList())

    @Test fun wholeObfPackage() {
        // paquete ofuscado x.y: las dos clases son de com.real
        val d = deob("com.real.A -> x.y.a:\ncom.real.B -> x.y.b:\nother.C -> z.c:\n")
        val t = FilterTranslator.toAgent(inc("com.real."), d)
        assertEquals(listOf("com.real.", "x."), t.filters.include)
        assertFalse(t.collapsed)
    }

    @Test fun mixedPackageGivesClassesWithSemicolon() {
        val d = deob("com.real.A -> x.y.a:\ncom.real.B -> x.y.b:\nother.C -> x.y.c:\n")
        assertEquals(listOf("com.real.", "x.y.a;", "x.y.b;"), FilterTranslator.toAgent(inc("com.real."), d).filters.include)
    }

    @Test fun keepsRealPrefix() {
        val t = FilterTranslator.toAgent(FilterSet(listOf("com.sin.mapping."), listOf("android.", "com.real.A;")), deob("com.real.A -> x.a:\n"))
        assertEquals(listOf("com.sin.mapping."), t.filters.include)
        assertEquals(listOf("android.", "com.real.A;", "x."), t.filters.exclude)
    }

    @Test fun noMappingIsIdentity() {
        val f = inc("com.real.")
        val t = FilterTranslator.toAgent(f, null)
        assertEquals(f, t.filters); assertFalse(t.collapsed)
    }

    @Test fun collapsesWhenTooBig() {
        // 20 000 clases de com.real repartidas en 100 paquetes ofuscados que comparten con otras tantas ajenas
        val sb = StringBuilder()
        for (i in 0 until 40_000) sb.append(if ((i / 100) % 2 == 0) "com.real.Clase$i" else "ajeno.Otra$i").append(" -> p${i % 100}.q.c$i:\n")
        val d = deob(sb.toString())
        val t = FilterTranslator.toAgent(inc("com.real."), d)
        assertTrue(t.collapsed)
        assertTrue(t.filters.include.size < 200)
        assertTrue(t.filters.include.contains("com.real."))
        assertTrue(Commands.filters(t.filters.include, t.filters.exclude).size <= 64 * 1024)
        assertTrue(Commands.filters(t.filters.include, t.filters.exclude).size <= 48 * 1024)
    }

    @Test fun collapsesDeeperThanLevelZero() {
        val sb = StringBuilder()
        for (i in 0 until 40_000) sb.append(if ((i / 100) % 2 == 0) "com.real.C$i" else "ajeno.O$i").append(" -> x.a${i % 300}.b${i % 301}.c${i % 7}.k$i:\n")
        val t = FilterTranslator.toAgent(inc("com.real."), deob(sb.toString()))
        assertTrue(t.collapsed)
        assertTrue(t.filters.include.size in 2..400)
        assertTrue(Commands.filters(t.filters.include, t.filters.exclude).size <= 48 * 1024)
    }

    @Test fun collapseNeverGrowsAndFitsAtTheEnd() {
        // paquetes de un solo segmento: bajar de nivel solo daría clases sueltas (más grande)
        val sb = StringBuilder()
        for (i in 0 until 30_000) sb.append(if (i % 2 == 0) "com.real.C$i" else "ajeno.O$i").append(" -> p$i.k:\n")
        val t = FilterTranslator.toAgent(inc("com.real."), deob(sb.toString()))
        assertTrue(t.collapsed)
        assertEquals("com.real.", t.filters.include.first())
        assertTrue(Commands.filters(t.filters.include, t.filters.exclude).size <= 48 * 1024)
    }

    @Test fun removedClassesAreNotTranslated() {
        val d = deob("com.real.A -> x.a:\ncom.real.B -> R8\$\$REMOVED\$\$CLASS\$\$1:\n")
        assertEquals(listOf("com.real.", "x."), FilterTranslator.toAgent(inc("com.real."), d).filters.include)
        assertEquals(listOf("com.real.B;"), FilterTranslator.toAgent(inc("com.real.B;"), d).filters.include)
    }

    @Test fun neverExcludesWhatIsIncluded() {
        val sb = StringBuilder()
        for (i in 0 until 40_000) sb.append(if (i % 2 == 0) "com.real.C$i" else "android.O$i").append(" -> x.q${i % 2000}.b${i % 3}.k$i:\n")
        val t = FilterTranslator.toAgent(FilterSet(listOf("com.real."), listOf("android.")), deob(sb.toString()), maxBytes = 8 * 1024)
        assertTrue(t.collapsed)
        assertTrue((t.filters.include.toSet() - "com.real.").intersect(t.filters.exclude.toSet()).isEmpty())
    }

    @Test fun nestedExcludeInsideIncludeStaysExcluded() {
        // a.* incluido y a.n.* excluido caen todos en el paquete ofuscado X: el paquete es mixto, así que va clase por clase
        val d = deob("a.One -> X.a:\na.Two -> X.b:\na.n.Three -> X.c:\na.n.Four -> X.d:\n")
        val t = FilterTranslator.toAgent(FilterSet(listOf("a."), listOf("a.n.")), d)
        assertFalse(t.collapsed)
        assertEquals(listOf("a.", "X.a;", "X.b;"), t.filters.include)
        assertEquals(listOf("a.n.", "X.c;", "X.d;"), t.filters.exclude)
        assertEquals(listOf("a.n.", "X."), FilterTranslator.toAgent(FilterSet(emptyList(), listOf("a.n.")), deob("a.n.Three -> X.c:\na.n.Four -> X.d:\n")).filters.exclude)
    }

    /** `Filter` del agente: gana el prefijo más largo, empate → exclude; 0 = ninguno, 1 = include, 2 = exclude. */
    private fun agent(name: String, f: FilterSet): Int {
        fun best(l: List<String>) = l.filter { if (it.endsWith(";")) it == "$name;" else name.startsWith(it) }.maxOfOrNull { it.length } ?: -1
        val i = best(f.include); val e = best(f.exclude)
        return if (i < 0 && e < 0) 0 else if (i > e) 1 else 2
    }

    @Test fun translatedDecisionEqualsRealDecisionOnRealExcerpt() {
        val text = FilterTranslatorTest::class.java.getResourceAsStream("/mapping/real-excerpt.txt")!!.bufferedReader().readText()
        val d = deob(text)
        val cases = listOf(
            FilterSet(listOf("com.lordmacu."), listOf("com.lordmacu.fixture.net.")),
            FilterSet(listOf("com.lordmacu.fixture."), listOf("com.lordmacu.fixture.MainActivity\$")),
            FilterSet(listOf("okhttp3."), listOf("okhttp3.tls.internal.der.DerReader")),
            FilterSet(listOf("okhttp3.tls.", "com.lordmacu.fixture.net.NetScenario;"), listOf("okhttp3.", "com.lordmacu.")),
            FilterSet(emptyList(), listOf("android.", "okhttp3.tls.", "com.lordmacu.fixture.MainActivity\$\$")),
        )
        for (f in cases) {
            val t = FilterTranslator.toAgent(f, d)
            assertFalse(t.collapsed)
            d.forEachClass { r, o -> assertEquals("$r ($o) con $f", agent(r, f), agent(o, t.filters)) }
        }
    }
}
