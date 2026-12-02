package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.R8Mapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MethodResolverTest {
    private val d = Deobfuscator(R8Mapping.parse(javaClass.getResourceAsStream("/mapping/sample.txt")!!.reader()))

    @Test fun realNameThroughMapping() {
        assertEquals(
            ResolvedMethod("Lcom/example/app/MainActivity;", "onCreate", "(Landroid/os/Bundle;)V"),
            MethodResolver.resolve("com.example.app.MainActivity.onCreate", null, d, emptyList()),
        )
        assertEquals(ResolvedMethod("Lc;", "a", "()V"), MethodResolver.resolve("Standalone.ping", null, d, emptyList()))
    }

    @Test fun ambiguousOverloadListsCandidates() {
        val e = assertThrows(InterventionException::class.java) { MethodResolver.resolve("com.example.app.util.Helper.calc", null, d, emptyList()) }
        assertTrue(e.message!!, e.message!!.contains("calc(I)I") && e.message!!.contains("calc(Ljava/lang/String;)I"))
    }

    @Test fun explicitSigWins() {
        assertEquals(ResolvedMethod("La/a;", "a", "(I)I"), MethodResolver.resolve("com.example.app.util.Helper.calc", "(I)I", d, emptyList()))
    }

    @Test fun withoutMappingUsesSeenMethods() {
        val seen = listOf(MethodRow("Lcom/x/Calculo;", "doble", "(I)I"))
        assertEquals(ResolvedMethod("Lcom/x/Calculo;", "doble", "(I)I"), MethodResolver.resolve("com.x.Calculo.doble", null, null, seen))
        assertThrows(InterventionException::class.java) { MethodResolver.resolve("com.x.Calculo.triple", null, null, seen) }
        assertEquals("(J)J", MethodResolver.resolve("com.x.Calculo.triple", "(J)J", null, seen).sig)
    }
}
