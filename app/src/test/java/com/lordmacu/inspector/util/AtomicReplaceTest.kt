package com.lordmacu.inspector.util

import java.io.File
import java.nio.file.AccessDeniedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AtomicReplaceTest {
    private val p = File("a").toPath()

    @Test fun reintentaYTerminaSiLuegoFunciona() {
        var calls = 0
        atomicReplace(p, p, attempts = 5, delayMs = 1, mover = { _, _ -> if (++calls < 3) throw AccessDeniedException("x") })
        assertEquals(3, calls)
    }

    @Test fun relanzaTrasAgotarIntentos() {
        var calls = 0
        assertThrows(AccessDeniedException::class.java) {
            atomicReplace(p, p, attempts = 4, delayMs = 1, mover = { _, _ -> calls++; throw AccessDeniedException("x") })
        }
        assertEquals(4, calls)
    }

    @Test fun otrasExcepcionesNoSeReintentan() {
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            atomicReplace(p, p, delayMs = 1, mover = { _, _ -> calls++; throw IllegalStateException() })
        }
        assertEquals(1, calls)
    }

    @Test fun writeAtomicallyEscribeYReemplaza() {
        val d = kotlin.io.path.createTempDirectory().toFile()
        val f = File(d, "x.txt")
        writeAtomically(f, "1".toByteArray()); writeAtomically(f, "2".toByteArray())
        assertEquals("2", f.readText())
        assertEquals(listOf("x.txt"), d.list()!!.toList())
        d.deleteRecursively()
    }
}
