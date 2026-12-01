package com.lordmacu.inspector.mapping

import org.junit.Assert.*
import org.junit.Test

/** Recorte REAL (R8 8.10.21, formato 2.2) de un mapping de la fixture: inlining, residualsignature, clases quitadas, sintéticas. */
class RealExcerptTest {
    private val text = RealExcerptTest::class.java.getResourceAsStream("/mapping/real-excerpt.txt")!!.bufferedReader().readText()
    private val map = R8Mapping.parse(text.reader())
    private val d = Deobfuscator(map)
    private val der = "Lokhttp3/tls/internal/der/DerReader;"
    private val ns = "Lcom/lordmacu/fixture/net/NetScenario;"

    @Test fun parsesWithoutBrokenLines() {
        assertEquals(0, map.brokenLines)
        assertEquals(7, map.classCount)
    }

    @Test fun removedClassesAreDetectedAndNotTranslated() {
        assertTrue(d.isRemoved("L_COROUTINE/ArtificialStackFrames;"))
        assertFalse(d.isRemoved(der))
        val seen = ArrayList<String>(); d.forEachClass { _, o -> seen.add(o) }
        assertEquals(5, seen.size); assertTrue(seen.none { it.startsWith("R8\$\$REMOVED") })
        assertNull(d.classByReal("_COROUTINE.ArtificialStackFrames"))
    }

    @Test fun residualSignaturesWin() {
        assertEquals("(LE0/i;)V", d.obfMethod(der, "<init>", "(Lokio/Source;)V")!!.sig)
        assertEquals(ObfMethod("LD0/w;", "d", "()LD0/u;"), d.obfMethod(der, "peekHeader", "()Lokhttp3/tls/internal/der/DerHeader;"))
        assertEquals(ObfField("d", "Ljava/util/ArrayList;"), d.obfField(der, "typeHintStack", "Ljava/util/List;"))
        assertEquals("(IIILY/e;)V", d.obfMethod(ns, "<init>", "(IIILkotlin/jvm/internal/DefaultConstructorMarker;)V")!!.sig)
    }

    @Test fun inlinedFramesAreNotMethods() {
        // línea 2:2: el de 4 parámetros es el callee inlineado en `<init>(int,int)`
        assertEquals("<init>", d.obfMethod(ns, "<init>", "(II)V")!!.name)
        assertTrue(d.isInlined(ns, "<init>", "(IIILkotlin/jvm/internal/DefaultConstructorMarker;)V"))
        // getBytesRead (calificado) inlineado en getByteCount: este sí es el método
        assertEquals("a", d.obfMethod(der, "getByteCount", "()J")!!.name)
        assertNull(d.obfMethod(der, "getBytesRead", "()J"))
        assertEquals(listOf(RealFrame("okio.RealBufferedSource", "getBuffer", 62), RealFrame("okhttp3.tls.internal.der.DerReader", "getByteCount", 46)),
            d.frames("LD0/w;", "a", 5))
    }

    @Test fun plainMembersAndSyntheticLambdas() {
        val ma = "Lcom/lordmacu/fixture/MainActivity;"
        assertEquals(ObfMethod(ma, "onResume", "()V"), d.obfMethod(ma, "onResume", "()V"))
        assertEquals("a", d.obfMethod(ma, "maybeRunScenario", "()V")!!.name)
        assertEquals("tv", d.realField(ma, "a"))
        // el cuerpo de la lambda sintética está calificado en MainActivity: no es "su" método
        assertNull(d.realMethod("Lb/a;", "run", "()V"))
        assertEquals("maybeRunScenario\$lambda\$1\$0", d.frames("Lb/a;", "run", 10).first().method)
    }
}
