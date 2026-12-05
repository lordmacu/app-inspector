package com.lordmacu.inspector.store

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTextTest {
    @Test fun writeAtomicWritesAndLeavesNoTmp() {
        val d = kotlin.io.path.createTempDirectory().toFile()
        val f = File(d, "a.cfg")
        ConfigText.writeAtomic(f, "uno\n")
        ConfigText.writeAtomic(f, "dos\n")
        assertEquals("dos\n", f.readText()); assertEquals(listOf("a.cfg"), d.list()!!.toList())
        d.deleteRecursively()
    }

    @Test fun writeAtomicRemovesTmpWhenMoveFails() {
        val d = kotlin.io.path.createTempDirectory().toFile()
        val f = File(d, "a.cfg").also { it.mkdirs(); File(it, "x").writeText("x") }  // destino = directorio no vacío: el move falla
        assertTrue(runCatching { ConfigText.writeAtomic(f, "z") }.isFailure)
        assertEquals(listOf("a.cfg"), d.list()!!.toList())
        d.deleteRecursively()
    }
}
