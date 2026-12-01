package com.lordmacu.inspector.mapping

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class HookLineTest {
    private val click = "Landroid/view/View;|performClick|()Z|ui|ui.click|this,this.mListenerInfo:Landroid/view/View\$ListenerInfo;.mOnClickListener:Landroid/view/View\$OnClickListener;,this.mID:I|"

    @Test fun inlineCases() {
        assertTrue(HookLine.isValid(click))
        assertTrue(HookLine.isValid("Lx/A;|m|(I[J)Z|c|c.n|arg1|ret,id"))
        assertFalse(HookLine.isValid("Lx/A;|m|()V|c|c.n||this"))                       // this en retorno
        assertFalse(HookLine.isValid("Lx/A;|m|()V|c|c.n|this.a:I.b:I.c:I.d:I|"))       // 4 saltos
        assertFalse(HookLine.isValid("Lx/A;|m|(I)V|c|c.n|arg3|"))                       // arg3 con 1 parámetro
        assertFalse(HookLine.isValid("Lx/A;|m|()V|c|c.n|this"))                         // falta un |
        assertFalse(HookLine.isValid("Lx/A;|m|()V|Cat|c.n|this|"))                      // mayúsculas
        assertFalse(HookLine.isValid("Lx/A;|m|()Z|c|c.n||ret.campo"))                   // ret.campo
        assertTrue(HookLine.isValid("Lx/A;|getX-impl|()I|c|c.n|this|"))                 // nombre Kotlin con guion
        assertFalse(HookLine.isValid("x/A;|m|()V|c|c.n|this|"))                         // clase mal formada
        assertFalse(HookLine.isValid("Lx/A\u0000junk;|m|()V|c|c.n|this|"))               // NUL
    }

    /** Regla de hooklines.txt (igual en hookspec_test.cpp): `\xHH` se decodifica a ese carácter antes de parsear. */
    private fun decodeEscapes(l: String) = Regex("""\\x([0-9a-fA-F]{2})""").replace(l) { it.groupValues[1].toInt(16).toChar().toString() }

    @Test fun sharedCases() {
        val f = File("../agent/test/data/hooklines.txt")
        // Archivo compartido con el test C++ de la gramática (los tests corren en app/).
        val lines = f.readLines().map(::decodeEscapes)
        assertTrue(lines.any { it.startsWith("ok ") } && lines.any { it.startsWith("bad ") })
        for (l in lines) when {
            l.startsWith("ok ") -> assertTrue(l, HookLine.isValid(l.removePrefix("ok ")))
            l.startsWith("bad ") -> assertFalse(l, HookLine.isValid(l.removePrefix("bad ")))
        }
    }
}
