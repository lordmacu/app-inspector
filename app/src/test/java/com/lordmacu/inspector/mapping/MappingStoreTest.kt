package com.lordmacu.inspector.mapping

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MappingStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun store() = MappingStore(File(tmp.root, "mappings"))

    @Test fun saveAndGetByVersion() {
        val s = store()
        assertEquals(8, s.save("com.x", "1.0", sample().byteInputStream()))
        assertEquals("Lcom/example/app/util/Helper;", MappingStore(File(tmp.root, "mappings")).get("com.x", "1.0")!!.realClass("La/a;"))
        val i = s.info("com.x").single()
        assertEquals("1.0", i.version); assertEquals(8, i.classes)
    }

    @Test fun cacheKeepsTwoMappingsAndEvictsTheOldest() {
        val s = store()
        for (p in listOf("com.a", "com.b")) s.save(p, "1.0", sample().byteInputStream())
        val a = s.get("com.a", "1.0"); val b = s.get("com.b", "1.0")
        assertSame(a, s.get("com.a", "1.0")); assertSame(b, s.get("com.b", "1.0"))  // alternar no vuelve a parsear
        s.save("com.c", "1.0", sample().byteInputStream())  // saca a com.a (el menos usado)
        assertSame(b, s.get("com.b", "1.0"))
        assertNotSame(a, s.get("com.a", "1.0"))
    }

    @Test fun otherVersionIsNull() {
        val s = store(); s.save("com.x", "1.0", sample().byteInputStream())
        assertNull(s.get("com.x", "2.0")); assertNull(s.get("otra", "1.0"))
    }

    @Test fun emptyOrNoClassesRejected() {
        val s = store()
        for (txt in listOf("", "# solo comentarios\n", "esto no es un mapping\n")) {
            try { s.save("com.x", "1.0", txt.byteInputStream()); fail() } catch (_: IllegalArgumentException) {}
        }
        assertNull(s.get("com.x", "1.0")); assertTrue(s.info("com.x").isEmpty())
        assertEquals(0, File(tmp.root, "mappings/com.x").list()!!.size)
    }

    @Test fun sizeCap() {
        val s = store()
        try { s.save("com.x", "1.0", sample().byteInputStream(), maxBytes = 100); fail() } catch (_: IllegalArgumentException) {}
        assertNull(s.get("com.x", "1.0"))
    }

    @Test fun namesAreValidatedAndDoNotCollide() {
        val s = store()
        for ((p, v) in listOf("" to "1", "a" to "")) try { s.save(p, v, sample().byteInputStream()); fail() } catch (_: IllegalArgumentException) {}
        s.save("a/b", "1.0", sample().byteInputStream()); s.save("a_b", "1.0", sample().byteInputStream())
        assertEquals(1, s.info("a/b").size); assertEquals(1, s.info("a_b").size)
        s.save("com.x", "v 1/rc", sample().byteInputStream())
        assertEquals("v 1/rc", s.info("com.x").single().version)
        s.save("..", "x", sample().byteInputStream())
        assertTrue(File(tmp.root, "mappings").list()!!.none { it == ".." || it.startsWith(".") })
    }

    @Test fun twoInstancesShareTheLockAndTheLatestFileWins() {
        val a = store(); val b = store()
        a.save("com.x", "1", sample().byteInputStream())
        assertEquals(8, a.get("com.x", "1")!!.classCount)
        b.save("com.x", "1", "Solo.Una -> a:\n".byteInputStream())
        assertEquals(1, a.get("com.x", "1")!!.classCount)
    }
}
