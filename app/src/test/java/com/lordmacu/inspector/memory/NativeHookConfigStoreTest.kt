package com.lordmacu.inspector.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeHookConfigStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val pkg = "com.x.app"

    @Test fun roundTripKeepsEveryField() {
        val list = listOf(
            NativeHookConfig("libcrypto.so", "SHA256_Update", "x1:64,x2", hw = false, maxHits = 5, all = true),
            NativeHookConfig("libcronet.so", "+0x10a1fc", "x0->+0x10=>+12:256", hw = true, maxHits = 1),
            NativeHookConfig("libc.so", "0x7f12340000", "", hw = false, maxHits = 1),
        )
        assertEquals(0, NativeHookConfigStore.save(tmp.root, pkg, list))
        assertEquals(list, NativeHookConfigStore.load(tmp.root, pkg))
    }

    @Test fun lastWinsPerKeyAndTheCapDropsTheRest() {
        val many = (1..NativeHookConfigStore.MAX + 3).map { NativeHookConfig("lib$it.so", "sym$it") }
        assertEquals(3, NativeHookConfigStore.save(tmp.root, pkg, many))
        assertEquals(NativeHookConfigStore.MAX, NativeHookConfigStore.load(tmp.root, pkg).size)

        val dup = listOf(NativeHookConfig("libz.so", "foo", maxHits = 1), NativeHookConfig("libz.so", "foo", maxHits = 9))
        NativeHookConfigStore.save(tmp.root, "com.dup", dup)
        assertEquals(listOf(NativeHookConfig("libz.so", "foo", maxHits = 9)), NativeHookConfigStore.load(tmp.root, "com.dup"))
    }

    @Test fun missingFileIsEmptyAndDamagedLinesAreSkipped() {
        assertEquals(emptyList<NativeHookConfig>(), NativeHookConfigStore.load(tmp.root, "com.none"))
        val f = tmp.root.resolve("nhook-com.x.app.txt")
        tmp.root.mkdirs()
        f.writeText("solo\tdos\n" + "libok.so\tsym\t\tfalse\t1\n")  // la primera línea es basura (5 campos exige)
        assertEquals(listOf(NativeHookConfig("libok.so", "sym")), NativeHookConfigStore.load(tmp.root, pkg))
    }

    @Test fun cfgLineEmitsAllOnlyWhenActive() {
        // sin all: 5 campos, idéntico a antes (el agente acepta 5 o 6)
        assertEquals("libcrypto.so|SHA256_Update|x1:64|0|1", NativeHookConfig("libcrypto.so", "SHA256_Update", "x1:64").cfgLine())
        // con all: 6º campo |1
        assertEquals("libcrypto.so|SHA256_Update|x1:64|0|1|1", NativeHookConfig("libcrypto.so", "SHA256_Update", "x1:64", all = true).cfgLine())
        assertNull(NativeHookConfig("li|b", "sym").cfgLine())  // un campo con '|' no es codificable
    }

    @Test fun errorAndClamp() {
        assertNull(NativeHookConfig("libc.so", "sym").error())
        assertTrue(NativeHookConfig("", "sym").error()!!.contains("módulo"))
        assertTrue(NativeHookConfig("libc.so", "a\tb").error()!!.contains("tabulador"))
        assertEquals(65535, NativeHookConfig("libc.so", "sym", maxHits = 99999).clamped().maxHits)
        assertEquals(1, NativeHookConfig("libc.so", "sym", maxHits = 0).clamped().maxHits)
    }
}
