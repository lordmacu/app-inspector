package com.lordmacu.inspector.memory

import com.lordmacu.inspector.wire.NativeModule
import org.junit.Assert.*
import org.junit.Test

class NativeMemTest {
    private val mods = listOf(
        NativeModule("libp.so", "/a/libp.so", 0x7000, 0x2000),
        NativeModule("libq.so", "/a/libq.so", 0x10000, 0x100),
    )

    @Test fun findJsonScannedTo() {
        val r = com.lordmacu.inspector.wire.AgentMessage.NativeHits(0, true, 4096, emptyList(), 0x7123)
        assertEquals("{\"sessionId\":9,\"truncated\":true,\"scannedBytes\":4096,\"scannedTo\":\"0x7123\",\"hits\":[]}", NativeMem.findJson(9, r, mods))
        assertTrue(NativeMem.findJson(9, com.lordmacu.inspector.wire.AgentMessage.NativeHits(0, false, 1, emptyList()), mods).contains("\"scannedTo\":null"))  // agente viejo
    }

    @Test fun classesJsonShape() {
        val r = com.lordmacu.inspector.wire.AgentMessage.ClassList(
            0, true, 70, 300,
            listOf(
                com.lordmacu.inspector.wire.ClassInfo(
                    "Lc/a;", "Ljava/lang/Object;", listOf("Lokhttp3/Interceptor;"),
                    listOf(com.lordmacu.inspector.wire.ClassMember("a", "(I)[B")),
                ),
            ),
        )
        assertEquals(
            "{\"sessionId\":9,\"truncated\":true,\"total\":70,\"scannedTo\":300,\"classes\":[" +
                "{\"class\":\"Lc/a;\",\"super\":\"Ljava/lang/Object;\",\"interfaces\":[\"Lokhttp3/Interceptor;\"]," +
                "\"methods\":[{\"name\":\"a\",\"sig\":\"(I)[B\"}]}]}",
            NativeMem.classesJson(9, r),
        )
    }

    @Test fun classesJsonAnnotations() {
        val r = com.lordmacu.inspector.wire.AgentMessage.ClassList(
            0, false, 1, 9,
            listOf(com.lordmacu.inspector.wire.ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), listOf(com.lordmacu.inspector.wire.ClassMember("m", "(I)V")))),
            annotations = listOf(com.lordmacu.inspector.wire.ClassAnn(0, 3, "m(I)V#0", "@x.Header(value=X-Sign)"), com.lordmacu.inspector.wire.ClassAnn(7, 0, "", "ignorada: hit fuera de rango")),
        )
        assertTrue(NativeMem.classesJson(9, r).contains("\"methods\":[{\"name\":\"m\",\"sig\":\"(I)V\"}],\"annotations\":[{\"member\":\"m(I)V#0\",\"kind\":\"parameter\",\"text\":\"@x.Header(value=X-Sign)\"}]}"))
    }

    @Test fun classesJsonAnnotationOverflowIsExplicit() {
        val r = com.lordmacu.inspector.wire.AgentMessage.ClassList(
            0, false, 1, 9, listOf(com.lordmacu.inspector.wire.ClassInfo("Lc/a;", "", emptyList(), emptyList())),
            annotations = listOf(com.lordmacu.inspector.wire.ClassAnn(0, 4, "", "5 anotaciones mas omitidas")),
        )
        assertTrue(NativeMem.classesJson(9, r).contains("\"kind\":\"omitted\",\"text\":\"5 anotaciones mas omitidas\""))
    }

    @Test fun classesJsonIncompleteScanIsDistinctKind() {
        val r = com.lordmacu.inspector.wire.AgentMessage.ClassList(
            0, true, 0, 9, listOf(com.lordmacu.inspector.wire.ClassInfo("Lc/a;", "", emptyList(), emptyList())),
            annotations = listOf(com.lordmacu.inspector.wire.ClassAnn(0, 5, "", "plazo agotado")),
        )
        assertTrue(NativeMem.classesJson(9, r).contains("\"kind\":\"incomplete\""))
        assertTrue(NativeMem.classesJson(9, com.lordmacu.inspector.wire.AgentMessage.ClassList(0, false, 0, 9, r.classes, annotations = listOf(com.lordmacu.inspector.wire.ClassAnn(0, 6, "", "fallo")))).contains("\"kind\":\"error\""))
    }

    @Test fun classesJsonAnnotatedAlwaysCarriesTheInitializationNote() {
        val r = com.lordmacu.inspector.wire.AgentMessage.ClassList(0, false, 0, 9, emptyList())
        assertTrue(NativeMem.classesJson(9, r, true).contains("\"note\":\"Lectura por reflexion"))
        assertFalse(NativeMem.classesJson(9, r).contains("note"))
    }

    @Test fun resolvesModuleOffsetAndAbsolute() {
        assertEquals(0x7010L, NativeMem.resolve("libp.so+0x10") { mods })
        assertEquals(0x1234L, NativeMem.resolve("0x1234") { error("no debe pedir módulos") })
        assertThrows(IllegalArgumentException::class.java) { NativeMem.resolve("nada.so+0x1") { mods } }
        assertThrows(IllegalArgumentException::class.java) { NativeMem.resolve("0xzz") { mods } }
    }

    @Test fun resolvesByPartialPathToDisambiguateSameName() {
        val two = listOf(
            NativeModule("libcrypto.so", "/apex/com.android.conscrypt/lib64/libcrypto.so", 0x1000, 0x1000),
            NativeModule("libcrypto.so", "/data/app/~~a/com.x/lib/arm64/libcrypto.so", 0x9000, 0x1000),
        )
        assertEquals(0x1010L, NativeMem.resolve("conscrypt/lib64/libcrypto.so+0x10") { two })  // elige la de apex por sufijo
        assertEquals(0x9010L, NativeMem.resolve("arm64/libcrypto.so+0x10") { two })             // la del APK
        assertEquals(0x1000L, NativeMem.resolve("libcrypto.so+0x0") { two })                    // sin '/': la de base más baja
    }

    @Test fun moduleMatchesBasenameOrPathSuffix() {
        val p = "/apex/com.android.conscrypt/lib64/libcrypto.so"
        assertTrue(NativeMem.moduleMatches(p, "libcrypto.so"))
        assertFalse(NativeMem.moduleMatches(p, "crypto.so"))        // sin '/': basename exacto
        assertTrue(NativeMem.moduleMatches(p, "conscrypt/lib64/libcrypto.so"))
        assertFalse(NativeMem.moduleMatches(p, "/data/libcrypto.so"))
        assertFalse(NativeMem.moduleMatches(p, ""))
        // el sufijo debe empezar en frontera de directorio
        assertFalse(NativeMem.moduleMatches("/x/myconscrypt/lib64/libcrypto.so", "crypt/lib64/libcrypto.so"))
        assertTrue(NativeMem.moduleMatches("/x/conscrypt/lib64/libcrypto.so", "conscrypt/lib64/libcrypto.so"))
        assertTrue(NativeMem.moduleMatches("/a/b.so", "/a/b.so"))
        assertTrue(NativeMem.moduleMatches("/x/a/b.so", "/a/b.so"))
    }

    @Test fun locatesAddress() {
        val (m, off) = NativeMem.locate(0x7abc, mods)!!
        assertEquals("libp.so", m.name); assertEquals(0xabcL, off)
        assertNull(NativeMem.locate(0x9000, mods))
        assertNull(NativeMem.locate(0x6fff, mods))
    }

    @Test fun formatsHexAndAscii() {
        val d = byteArrayOf(0x41, 0x00, 0x7f, 0xff.toByte())
        assertEquals("41 00 7f ff", NativeMem.hexDump(d))
        assertEquals("A...", NativeMem.ascii(d))
        val j = NativeMem.readJson(3, 0x7010, d, NativeMem.locate(0x7010, mods))
        assertTrue(j, j.contains("\"module\":\"libp.so+0x10\"") && j.contains("\"hex\":\"41 00 7f ff\"") && j.contains("\"address\":\"0x7010\""))
    }
}
