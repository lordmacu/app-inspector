package com.lordmacu.inspector.intervene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BpConfigStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val pkg = "com.x.app"

    @Test fun roundTripKeepsEveryField() {
        val list = listOf(
            BpConfig("com.x.Auth.login", "(Ljava/lang/String;)Z", line = -1, once = true, main = true, timeoutS = 20, cond = ""),
            BpConfig("a.B.c", sig = null, line = 42, once = false, main = false, timeoutS = 0,
                cond = "this.token:Ljava/lang/String;==\"abc\""),  // condición con comillas y descriptor
        )
        assertEquals(0, BpConfigStore.save(tmp.root, pkg, list))
        assertEquals(list, BpConfigStore.load(tmp.root, pkg))
    }

    @Test fun lastWinsPerKeyAndTheCapDropsTheRest() {
        val many = (1..BpConfigStore.MAX + 2).map { BpConfig("com.x.C.m$it") }
        assertEquals(2, BpConfigStore.save(tmp.root, pkg, many))
        assertEquals(BpConfigStore.MAX, BpConfigStore.load(tmp.root, pkg).size)

        // misma clave (método+firma+línea) pero distinto timeout: gana la última
        val dup = listOf(BpConfig("com.x.C.m", "()V", 1, timeoutS = 5), BpConfig("com.x.C.m", "()V", 1, timeoutS = 30))
        BpConfigStore.save(tmp.root, "com.dup", dup)
        assertEquals(listOf(BpConfig("com.x.C.m", "()V", 1, timeoutS = 30)), BpConfigStore.load(tmp.root, "com.dup"))
    }

    @Test fun errorAndClamp() {
        assertNull(BpConfig("com.x.C.m").error())
        assertTrue(BpConfig("sinpunto").error()!!.contains("Método"))
        assertTrue(BpConfig("com.x.C.m", cond = "a\tb").error()!!.contains("tabulador"))
        assertEquals(-1, BpConfig("com.x.C.m", line = 0).clamped().line)
        assertEquals(600, BpConfig("com.x.C.m", timeoutS = 9999).clamped().timeoutS)
    }
}
