package com.lordmacu.inspector.capture

import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue

/** La copia `stack` del agente: texto, un marco por línea `Lclase;|método|firma|línea`. Se rinde como `Clase.método(firma):línea`. */
object CaptureStack {
    const val STEP = "stack"
    const val TRUNCATED = "..."

    /** null si el texto no es una pila (línea sin 4 campos o con línea no numérica); "" es una pila vacía. */
    fun render(raw: String, names: NameResolver): List<String>? {
        if (raw.isEmpty()) return emptyList()
        return raw.split('\n').map { l ->
            if (l == TRUNCATED) return@map l  // el agente cortó marcos (bytes o tiempo): se muestra tal cual al final
            val f = l.split('|')
            if (f.size != 4 || f[3].toIntOrNull() == null) return null
            val def = names.def(AgentMessage.MethodDef(0, f[0], f[1], f[2]))
            names.cls(def.classSig) + "." + def.name + f[2] + ":" + f[3]
        }
    }

    /** Saca de [copies] la copia `stack` válida (la primera); una malformada o que no es texto se queda como copia normal. */
    fun split(copies: List<ObjCopy>, names: NameResolver): Pair<List<String>?, List<ObjCopy>> {
        var stack: List<String>? = null
        val rest = copies.filter { c ->
            val raw = (c.root as? WireValue.Str)?.text
            val r = if (stack == null && c.step == STEP && raw != null) render(raw, names) else null
            if (r != null) stack = r
            r == null
        }
        return stack to rest
    }
}
