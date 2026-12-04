package com.lordmacu.inspector.mapping

import java.io.Reader
import org.junit.Assert.*
import org.junit.Test

internal fun sample(): String = R8MappingTest::class.java.getResourceAsStream("/mapping/sample.txt")!!.bufferedReader().readText()
internal fun deob(text: String = sample()) = Deobfuscator(R8Mapping.parse(text.reader()))

class R8MappingTest {
    private val d = deob()

    @Test fun simpleClassAndMembers() {
        assertEquals(8, R8Mapping.parse(sample().reader()).classCount)
        assertEquals("Lcom/example/app/util/Helper;", d.realClass("La/a;"))
        assertEquals("Lq/Z;", d.realClass("Lq/Z;"))
        assertEquals("La/a;", d.obfClass("Lcom/example/app/util/Helper;"))
        assertNull(d.obfClass("Lno/Existe;"))
        assertEquals("name", d.realField("La/a;", "a"))
        assertEquals(ObfField("a", "Ljava/lang/String;"), d.obfField("Lcom/example/app/util/Helper;", "name", "Ljava/lang/String;"))
        assertEquals(RealMethod("onCreate", "(Landroid/os/Bundle;)V"), d.realMethod("Lcom/example/app/MainActivity;", "onCreate", "(Landroid/os/Bundle;)V"))
        assertEquals(ObfMethod("La/a;", "a", "(I)I"), d.obfMethod("Lcom/example/app/util/Helper;", "calc", "(I)I"))
    }

    @Test fun inlineRangesGiveTwoFrames() {
        val m = deob("a.B -> x.y:\n    1:5:void a():10:14 -> b\n    1:5:void other.C.c():20 -> b\n")
        val f = m.frames("Lx/y;", "b", 3)
        assertEquals(listOf(RealFrame("a.B", "a", 12), RealFrame("other.C", "c", 20)), f)
        assertEquals(emptyList<RealFrame>(), m.frames("Lx/y;", "b", 9))
        // sample: callee inlineado (Other.helper) + llamador (work)
        assertEquals(listOf(RealFrame("com.example.app.util.Other", "helper", 101), RealFrame("com.example.app.util.Helper", "work", 50)),
            d.frames("La/a;", "b", 2))
        assertEquals(listOf(RealFrame("com.example.app.util.Helper", "work", 62)), d.frames("La/a;", "b", 6))
    }

    @Test fun sameClassInlinedCalleeIsNotTheMethod() {
        // `helper` solo existe inlineado en `work` (obf e): no es enganchable; `e` es `work`
        assertNull(d.obfMethod("Lcom/example/app/util/Helper;", "helper2", "()V"))
        assertTrue(d.isInlined("Lcom/example/app/util/Helper;", "helper2", "()V"))
        assertEquals("work2", d.realMethod("La/a;", "e", "()V")!!.name)
        assertEquals(ObfMethod("La/a;", "e", "()V"), d.obfMethod("Lcom/example/app/util/Helper;", "work2", "()V"))
        assertEquals(listOf(RealFrame("com.example.app.util.Helper", "helper2", 71), RealFrame("com.example.app.util.Helper", "work2", 50)),
            d.frames("La/a;", "e", 10))
    }

    @Test fun qualifiedMethodWithoutRangeIsRealMethodOfTheObfClass() {
        // Forma real de la fixture (fusion de clases): `E.c` aloja `PersistentList.add` calificado y sin rango de inlining.
        val m = deob("a.AbstractList -> E.c:\n    a.PersistentList a.PersistentList.add(int,java.lang.Object) -> b\n    a.PersistentList a.PersistentList.add(java.lang.Object) -> b\n")
        assertEquals(RealFrame("a.PersistentList", "add", 0), m.candidates("LE/c;", "b").first())
        assertEquals("add", m.realMethod("LE/c;", "b", "(ILjava/lang/Object;)La/PersistentList;")?.name)
        assertEquals(2, m.realMethodsNamed("LE/c;", "b").size)
    }

    @Test fun residualSignatureHonored() {
        val m = ObfMethod("La/a;", "f", "(La/d;)V")
        assertEquals(m, d.obfMethod("Lcom/example/app/util/Helper;", "resid", "(Lcom/example/app/util/Other;I)V"))
        assertEquals("resid", d.realMethod("La/a;", "f", "(La/d;)V")!!.name)
        assertEquals(ObfField("g", "Ljava/util/ArrayList;"), d.obfField("Lcom/example/app/util/Helper;", "items", "Ljava/util/List;"))
    }

    @Test fun metadataAndCompilerCommentsIgnored() {
        val m = R8Mapping.parse(sample().reader())
        assertEquals(0, m.brokenLines)
        assertEquals("count", d.realField("Lcom/example/app/MainActivity;", "a"))
    }

    @Test fun overloadsSharingObfNameResolvedBySignature() {
        assertEquals("(I)I", d.realMethod("La/a;", "a", "(I)I")!!.sig)
        assertEquals("(Ljava/lang/String;)I", d.realMethod("La/a;", "a", "(Ljava/lang/String;)I")!!.sig)
        assertEquals("calc", d.realMethod("La/a;", "a", "(Ljava/lang/String;)I")!!.name)
        assertNull(d.realMethod("La/a;", "a", "(J)I"))
    }

    @Test fun repackagedClassWithoutPackage() {
        assertEquals("LStandalone;", d.realClass("Lc;"))
        assertEquals("Lc;", d.obfClass("LStandalone;"))
        assertEquals(ObfMethod("Lc;", "a", "()V"), d.obfMethod("LStandalone;", "ping", "()V"))
    }

    @Test fun brokenLineCountedNotFatal() {
        val m = R8Mapping.parse("    suelta -> x\nok.A -> a:\n    esto no es un miembro\n    int f -> b\nrota sin flecha:\nok.B -> c:\n    1:x:void m() -> a\n".reader())
        assertEquals(4, m.brokenLines)
        assertEquals(2, m.classCount)
        assertEquals("f", Deobfuscator(m).realField("La;", "b"))
    }

    @Test fun hostedSkipsInlinedFrameEvenWithTwoPositionCaller() {
        // El llamador escribe su posición como `:20:20` (dos posiciones): el parser no marca el callee como inlineado.
        val inl = "a.Otra -> a.c:\n    1:3:void a.Fusion.poner(int):136:137 -> m\n    1:3:void foo():20:20 -> m\n"
        assertNull(deob(inl).obfMethodHosted("La/Fusion;", "poner", "(I)V"))
        assertEquals(ObfMethod("La/d;", "p", "(I)V"),
            deob(inl + "a.Destino -> a.d:\n    0:4:void a.Fusion.poner(int):136:137 -> p\n").obfMethodHosted("La/Fusion;", "poner", "(I)V"))
    }

    @Test fun mentionedSeesListedInlinedAndHostedLinesOnly() {
        val m = deob("a.B -> x.y:\n    void uno() -> a\n    1:2:void dos():5 -> b\n    1:2:void tres():9 -> b\n" +
            "a.C -> x.z:\n    1:2:void a.B.cuatro():7 -> c\n    1:2:void cinco():8 -> c\n")
        for (n in listOf("uno", "dos", "tres", "cuatro")) assertTrue(n, m.mentioned("La/B;", n, "()V"))
        assertFalse(m.mentioned("La/B;", "seis", "()V"))
        assertFalse(m.mentioned("La/B;", "uno", "(I)V"))
    }

    @Test fun obfFieldsNamedListsEverySameNameField() {
        val m = deob("a.B -> x.y:\n    int valor -> a\n    java.lang.String valor -> b\n    long otro -> c\n")
        assertEquals(listOf(ObfField("a", "I"), ObfField("b", "Ljava/lang/String;")), m.obfFieldsNamed("La/B;", "valor"))
        assertEquals(listOf(ObfField("c", "J")), m.obfFieldsNamed("La/B;", "otro"))
        assertEquals(emptyList<ObfField>(), m.obfFieldsNamed("La/B;", "nada"))
    }

    @Test fun synthetic200kClasses() {
        val rt = Runtime.getRuntime()
        // nombres y firmas variados (pool realista): ~1 M de firmas y nombres distintos
        fun used(): Long { repeat(3) { System.gc() }; return rt.totalMemory() - rt.freeMemory() }
        val lines = sequence {
            for (i in 0 until 200_000) {
                yield("com.app.p${i % 500}.Clase$i -> a.b${i % 40}.c$i:")
                for (k in 0 until 5) yield("    ${k + 1}:${k + 3}:void metodo${k}_$i(int,com.app.p${(i + k) % 500}.Clase${(i * 7 + k) % 200_000},java.lang.String[]):${k * 10}:${k * 10 + 2} -> m$k")
            }
        }.iterator()
        val reader = object : Reader() {
            var cur = ""; var pos = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                while (pos >= cur.length) { if (!lines.hasNext()) return -1; cur = lines.next() + "\n"; pos = 0 }
                val n = minOf(len, cur.length - pos); cur.toCharArray(cbuf, off, pos, pos + n); pos += n; return n
            }
            override fun close() {}
        }
        val before = used(); val t0 = System.nanoTime()
        val m = R8Mapping.parse(reader)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val d = Deobfuscator(m)
        val heap = used() - before
        assertEquals(200_000, m.classCount)
        assertEquals(0, m.brokenLines)
        // Tope holgado: solo atrapa algo cuadrático; un tope ajustado falla con la máquina cargada (lo que importa es el heap).
        if (com.lordmacu.inspector.PerfGate.on) assertTrue("tardó $ms ms", ms < 60_000)
        assertTrue("heap retenido ${heap shr 20} MB", heap < 150L shl 20)
        assertEquals("Lcom/app/p3/Clase3;", d.realClass("La/b3/c3;"))
        assertEquals("metodo2_3", d.realMethod("La/b3/c3;", "m2", "(ILcom/app/p5/Clase23;[Ljava/lang/String;)V")!!.name)
    }
}
