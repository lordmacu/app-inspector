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
        is WireValue.Bytes -> bytes(v)
    }

    private const val BYTES_PREVIEW = 32

    /** `bytes[N]` (N = largo original) + los primeros 32 bytes en hex; `…` si hay más o el agente cortó. */
    private fun bytes(v: WireValue.Bytes): String {
        val shown = minOf(v.data.size, BYTES_PREVIEW)
        val sb = StringBuilder("bytes[").append(v.totalLen).append(']')
        if (shown > 0) sb.append(' ')
        for (i in 0 until shown) sb.append("%02x".format(v.data[i].toInt() and 0xFF))
        if (v.truncated || v.data.size > shown) sb.append('…')
        return sb.toString()
    }

    private fun indent(d: Int) = "  ".repeat(d)

    private fun dotted(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')

    private fun simple(sig: String) = dotted(sig).substringAfterLast('.')

    private fun name(key: Long, defs: Map<Long, MethodDef>): String =
        defs[key]?.let { dotted(it.classSig) + "." + it.name } ?: ("0x" + java.lang.Long.toHexString(key))
}
