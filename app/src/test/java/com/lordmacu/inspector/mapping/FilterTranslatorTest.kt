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
        assertEquals(listOf("android.", "com.real.A;", "x.a;"), t.filters.exclude)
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
}
