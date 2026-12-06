package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.R8Mapping
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.*
import org.junit.Test

class CaptureStackTest {
    private val names = NameResolver.of(Deobfuscator(R8Mapping.parse("com.x.Repo -> k1.d:\n    byte[] leerBytes(int) -> b\n".reader())))
    private fun strCopy(step: String, v: String) = ObjCopy(step, 0, WireValue.Str(v, false), null, emptyList())

    @Test fun rendersRealNamesAndKeepsUnmappedFramesAsIs() {
        assertEquals(
            listOf("com.x.Repo.leerBytes(I)[B:15", "k1.e.a(I)V:-1"),
            CaptureStack.render("Lk1/d;|b|(I)[B|15\nLk1/e;|a|(I)V|-1", names),
        )
    }

    @Test fun malformedTextIsNotAStack() {
        assertNull(CaptureStack.render("Lk1/d;|b|(I)[B", names))          // 3 campos
        assertNull(CaptureStack.render("Lk1/d;|b|(I)[B|x", names))        // línea no numérica
        assertNull(CaptureStack.render("Lk1/d;|b|(I)[B|1\nbasura", names))
        assertEquals(emptyList<String>(), CaptureStack.render("", names)) // pila vacía (error JVMTI en el agente) es válida
    }

    @Test fun truncationMarkerKeepsTheWholeStackValid() {
        assertEquals(
            listOf("com.x.Repo.leerBytes(I)[B:15", "..."),
            CaptureStack.render("Lk1/d;|b|(I)[B|15\n...", names),  // el agente cortó marcos: el llamador directo se conserva
        )
        assertNull(CaptureStack.render("Lk1/d;|b|(I)[B|15\nLk1/e;|a|(I", names))  // un marco a medias sigue siendo inválido
    }

    @Test fun splitSeparatesStackFromCopies() {
        val normal = strCopy("arg0", "hola")
        val (stack, rest) = CaptureStack.split(listOf(normal, strCopy("stack", "Lk1/d;|b|(I)[B|15")), names)
        assertEquals(listOf("com.x.Repo.leerBytes(I)[B:15"), stack)
        assertEquals(listOf(normal), rest)
    }

    @Test fun malformedOrNonStringStackCopyStaysAsNormalCopy() {
        val bad = strCopy("stack", "no es una pila")
        val notStr = ObjCopy("stack", 0, WireValue.Obj("a.B", 1), null, emptyList())
        val (stack, rest) = CaptureStack.split(listOf(bad, notStr), names)
        assertNull(stack)
        assertEquals(listOf(bad, notStr), rest)
    }
}
