package com.lordmacu.inspector.wire

import com.lordmacu.inspector.wire.AgentMessage.*

object TextFormat {
    /** Línea de traza para ENTER/EXIT; null para el resto de mensajes. */
    fun line(m: AgentMessage, defs: Map<Long, MethodDef>): String? = when (m) {
        is Enter -> indent(m.depth) + "-> " + name(m.key, defs) + "(" + m.args.joinToString(", ") { value(it) } + ")"
        is Exit -> indent(m.depth) + "<- " + name(m.key, defs) +
            (if (m.value is WireValue.Void) "" else " = " + value(m.value)) +
            (if (m.threw) " !exception" else "")
        else -> null
    }

    fun value(v: WireValue): String = when (v) {
        WireValue.Void -> ""
        WireValue.Null -> "null"
        is WireValue.IntV -> v.v.toString()
        is WireValue.LongV -> v.v.toString()
        is WireValue.FloatV -> v.v.toString()
        is WireValue.DoubleV -> v.v.toString()
        is WireValue.BoolV -> v.v.toString()
        is WireValue.CharV -> "'" + v.v + "'"
        is WireValue.Str -> "\"" + v.text + "\"" + if (v.truncated) "…" else ""
        is WireValue.Obj -> simple(v.classSig) + "@" + Integer.toHexString(v.hash)
        is WireValue.Arr -> simple(v.classSig) + "[" + v.length + "]@" + Integer.toHexString(v.hash)
        is WireValue.Boxed -> value(v.value)
        WireValue.Unreadable -> "<?>"
    }

    private fun indent(d: Int) = "  ".repeat(d)

    private fun dotted(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')

    private fun simple(sig: String) = dotted(sig).substringAfterLast('.')

    private fun name(key: Long, defs: Map<Long, MethodDef>): String =
        defs[key]?.let { dotted(it.classSig) + "." + it.name } ?: ("0x" + java.lang.Long.toHexString(key))
}
