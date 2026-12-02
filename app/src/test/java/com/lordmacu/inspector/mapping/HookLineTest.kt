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

    @Test fun captureLines() {
        val base = "Lcom/lordmacu/fixture/mem/Sesion;|iniciar|*|capture|cap.Sesion.iniciar|this*1,args*3|ret*3"
        assertTrue(HookLine.isValid("$base|nodos=128,ms=2,porSeg=20"))
        assertTrue(HookLine.isValid("$base|off"))
        assertTrue(HookLine.isValid(base))
        assertTrue(HookLine.isValid("Lx/A;|m|(I)V|capture|cap.m|arg0*2|ret*1|bytes=60000,rafaga=1000"))
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*1|this*3"))        // this en retorno
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|ret*3|"))               // ret en entrada
        assertFalse(HookLine.isValid("Lx/A;|m|*|net|n.m|this|"))                      // * fuera de capture
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*9|"))
        assertFalse(HookLine.isValid("Lx/A;|m|(I)V|capture|cap.m|arg0|"))             // paso común
        assertFalse(HookLine.isValid("Lx/A;|m|(I)V|capture|cap.m|arg1*2|"))           // arg1 con 1 parámetro
        assertFalse(HookLine.isValid("Lx/A;|m|()V|c|c.n|this||nodos=1"))              // 8.ª columna sin capture
        assertFalse(HookLine.isValid("$base|foo=1"))
        assertFalse(HookLine.isValid("$base|bytes=70000"))
        assertFalse(HookLine.isValid("$base|porSeg=0"))
        assertFalse(HookLine.isValid("$base|"))
    }

    @Test fun captureAlignedWithAgentParser() {  // el parser C++ acepta ceros a la izquierda en opciones (no en la profundidad), y opciones repetidas
        assertTrue(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*1||nodos=007,nodos=8"))
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*01|"))
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*1|args*2"))
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*1||nodos=0"))
        assertFalse(HookLine.isValid("Lx/A;|m|*|capture|cap.m|this*1||nodos=+5"))
        assertFalse(HookLine.isValid("Lx/A;|m|()V|c|c.N|this|"))
    }
}
