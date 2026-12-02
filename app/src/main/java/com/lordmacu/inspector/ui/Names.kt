package com.lordmacu.inspector.ui

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Retrace
import com.lordmacu.inspector.wire.AgentMessage

/** Traduce nombres que vienen del agente (ofuscados por R8) a los reales al MOSTRARLOS; los datos guardados no cambian. */
interface NameResolver {
    /** Clase con puntos (`com.x.Y`) a partir de un descriptor (`Lcom/x/Y;`, también arreglos). */
    fun cls(sig: String): String

    /** `com.x.Y.metodo` (sin firma). */
    fun method(def: AgentMessage.MethodDef): String

    /** Misma definición con clase y nombre reales (la firma queda como llegó). */
    fun def(d: AgentMessage.MethodDef): AgentMessage.MethodDef

    /** Clase con puntos a partir de un nombre con puntos (los tramos de pantalla traen `com.x.Y`). */
    fun dotted(name: String): String = cls("L" + name.replace('.', '/') + ";")

    /** Frames reales (`clase.método(Archivo.kt:línea)`) de un punto de excepción `a.b.c.m` + línea; sin mapping, el texto tal cual. */
    fun retrace(methodText: String, line: Int, pc: Int = -1): List<String>

    companion object {
        val Raw: NameResolver = Mapped(null)
        fun of(d: Deobfuscator?): NameResolver = if (d == null) Raw else Mapped(d)
    }

    private class Mapped(private val d: Deobfuscator?) : NameResolver {
        private fun plain(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')

        override fun retrace(methodText: String, line: Int, pc: Int): List<String> = Retrace.format(Retrace.fromHook(d, methodText, line, pc))

        override fun cls(sig: String): String = plain(d?.realClass(sig) ?: sig)

        override fun def(d0: AgentMessage.MethodDef): AgentMessage.MethodDef {
            val m = d ?: return d0
            val name = m.realMethod(d0.classSig, d0.name, d0.sig)?.name ?: d0.name
            return d0.copy(classSig = m.realClass(d0.classSig), name = name)
        }

        override fun method(def: AgentMessage.MethodDef): String = def(def).let { plain(it.classSig) + "." + it.name }
    }
}
