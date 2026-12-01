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
}
