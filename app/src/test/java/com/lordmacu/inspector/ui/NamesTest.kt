package com.lordmacu.inspector.ui

import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.wire.AgentMessage.MethodDef
import org.junit.Assert.assertEquals
import org.junit.Test

class NamesTest {
    private val def = MethodDef(1, "La/a;", "b", "()V")

    @Test fun rawKeepsObfuscated() {
        assertEquals("a.a", NameResolver.Raw.cls("La/a;"))
        assertEquals("a.a.b", NameResolver.Raw.method(def))
        assertEquals(def, NameResolver.Raw.def(def))
        assertEquals("a.a", NameResolver.of(null).dotted("a.a"))
    }

    @Test fun mappingTranslatesClassAndMethod() {
        val n = NameResolver.of(deob())
        assertEquals("com.example.app.util.Helper", n.cls("La/a;"))
        assertEquals("com.example.app.util.Helper", n.dotted("a.a"))
        assertEquals("com.example.app.util.Helper.work", n.method(def))
        assertEquals("Lcom/example/app/util/Helper;", n.def(def).classSig)
        // sin entrada en el mapping se queda tal cual
        assertEquals("z.z.q", n.method(MethodDef(2, "Lz/z;", "q", "()V")))
    }
}

class MappingLineTest {
    @Test fun lineSaysVersionAndClasses() {
        assertEquals("mapping.txt: 1.2 (3045 clases)", mappingLine(MappingState("1.2", 3045)))
        assertEquals("mapping.txt: 1.2 (1 clase)", mappingLine(MappingState("1.2", 1)))
        assertEquals("mapping.txt: ninguno para la versión 1.2", mappingLine(MappingState("1.2", null)))
    }
}
