package com.lordmacu.inspector.query

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NetKeepTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun keep() = NetKeep(File(tmp.root, "netkeep"))

    /** QueryServer atiende cada conexión en su hilo: reglas y pins en paralelo no se pisan (leer-modificar-escribir del mismo archivo). */
    @Test fun `reglas y pins concurrentes no se pierden`() {
        val k = keep()
        val ts = (0 until 16).map { i -> Thread { repeat(10) { j -> if (i % 2 == 0) k.addRule("com.x", "r$i-$j") else k.setPin("com.x", 1, (i * 100 + j).toLong(), true) } } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(80, k.rules("com.x").size)
        assertEquals(80, k.pins("com.x", 1).size)
    }

    @Test fun `ruleMatches subcadena sin mayusculas y glob`() {
        val k = keep()
        assertTrue(k.ruleMatches("api", "https://H/API/x"))
        assertFalse(k.ruleMatches("zzz", "https://h/api"))
        assertTrue(k.ruleMatches("h/*/x", "https://h/a/b/X"))
        assertFalse(k.ruleMatches("h/*/y", "https://h/a/x"))
        assertTrue(k.ruleMatches("*", "lo que sea"))
        // Los metacaracteres de regex del patrón son literales.
        assertFalse(k.ruleMatches("a.b*c", "https://axbxc"))
        assertTrue(k.ruleMatches("a.b*c", "https://a.b-c"))
    }

    @Test fun `matcher compila una vez y casa cualquiera de las reglas`() {
        val m = keep().matcher(listOf("login", "cdn/*.png"))
        assertTrue(m("https://h/Login"))
        assertTrue(m("https://cdn/a/b.PNG"))
        assertFalse(m("https://h/other"))
        assertFalse(keep().matcher(emptyList())("x"))
    }

    @Test fun `reglas se persisten, son idempotentes y clearRule las quita`() {
        val k = keep()
        k.addRule("p", "a"); k.addRule("p", "a"); k.addRule("p", "b"); k.addRule("p", " ")
        assertEquals(listOf("a", "b"), k.rules("p"))
        assertTrue(keep().matches("p", "xxbxx"))
        assertEquals(1, k.clearRule("p", "a"))
        assertEquals(0, k.clearRule("p", null))
        assertEquals(emptyList<String>(), k.rules("p"))
        assertEquals(0, k.clearRule("otro", null))
    }

    @Test fun `pins por sesion y por paquete`() {
        val k = keep()
        k.setPin("p", 1, 5, true); k.setPin("p", 1, 7, true); k.setPin("p", 2, 9, true)
        assertEquals(setOf(5L, 7L), k.pins("p", 1))
        k.setPin("p", 1, 5, false)
        assertEquals(setOf(7L), k.pins("p", 1))
        assertEquals(emptySet<Long>(), k.pins("q", 1))
    }

    @Test fun `un archivo corrupto se trata como vacio`() {
        val k = keep()
        File(tmp.root, "netkeep").mkdirs()
        File(tmp.root, "netkeep/p.json").writeText("{no es json")
        assertEquals(emptyList<String>(), k.rules("p"))
        assertEquals(emptySet<Long>(), k.pins("p", 1))
        k.addRule("p", "a")
        assertEquals(listOf("a"), k.rules("p"))
    }
}
