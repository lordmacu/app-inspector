package com.lordmacu.inspector.wire

import com.lordmacu.inspector.wire.AgentMessage.*

object TextFormat {
    /** Línea de traza para ENTER/EXIT; null para el resto de mensajes. */
    fun line(m: AgentMessage, defs: Map<Long, MethodDef>): String? = when (m) {
        is Enter -> indent(m.depth) + "-> " + name(m.key, defs) + "(" + m.args.joinToString(", ") { value(it) } + ")"
        is Exit -> indent(m.depth) + "<- " + name(m.key, defs) +
            (if (m.value is WireValue.Void) "" else " = " + value(m.value)) +
            (if (m.threw) " !exception" else "")
        // Una línea `[native] <tipo> <nombre>` por librería (sin librerías: nada que imprimir).
        is NativeLibs -> m.libs.joinToString("\n") { escape("[native] ${it.kindLabel} ${it.name}") }.ifEmpty { null }
        else -> null
    }

    /**
     * Línea de un gancho: `[net] tls.read #77 bytes[5] 68656c6c6f`; `[prefs] put clave=valor` (categoría prefs con
     * clave y valor). `#obj` solo si el gancho trae identidad de objeto.
     */
    fun hookLine(h: Hook, defs: Map<Int, HookDef>, classNames: (String) -> String = { it }): String {
        val d = defs[h.hookId]
        val sb = StringBuilder("[").append(d?.category ?: "?").append("] ").append(d?.name ?: ("hook#" + h.hookId))
        if (h.objId != 0L) sb.append(" #").append(h.objId)
        val special = special(d, h.values)
        if (special != null) sb.append(' ').append(special) else h.values.forEach { sb.append(' ').append(value(it, classNames)) }
        return escape(sb.toString())
    }

    /** Tope de texto de una copia en [captureLine] (después, `…`). */
    const val COPY_TEXT_MAX = 2000

    /**
     * Línea de un HOOK de un gancho `capture` (fase 5): `[capture] cap.X entrada|retorno omitidas=O recortadas=R <firma>
     * this=Sesion{intentos=0, …} arg0=…`; una copia con banderas o cortada lleva ` (recortada)`. El resumen por segundo
     * (solo los dos contadores) sale como `[capture] cap.X resumen omitidas=O recortadas=R`.
     */
    fun captureLine(h: Hook, d: HookDef?, classNames: (String) -> String = { it }): String {
        val v = h.values
        val sb = StringBuilder("[capture] ").append(d?.name ?: ("hook#" + h.hookId))
        val counts = " omitidas=" + plain(v.getOrElse(0) { WireValue.Unreadable }) + " recortadas=" + plain(v.getOrElse(1) { WireValue.Unreadable })
        if (v.size <= 2) return escape(sb.append(" resumen").append(counts).toString())
        sb.append(if (h.phase == 0) " entrada" else " retorno").append(counts).append(' ').append(plain(v[2]))
        for (x in v.drop(3)) {
            sb.append(' ')
            if (x !is WireValue.Bytes) { sb.append(value(x, classNames)); continue }
            val c = try { CopyCodec.decode(x.data) } catch (_: ProtocolException) { sb.append("<copia inválida>"); continue }
            sb.append(c.step).append('=').append(copyText(c, classNames))
            if (c.flags != 0 || c.truncated || x.truncated) sb.append(" (recortada)")
        }
        return escape(sb.toString())
    }

    /** Una copia como `Token{valor="tk-7f3a", expira=…}` (nombres cortos); un objeto no copiado sale `Perfil{…}`. */
    fun copyText(c: ObjCopy, classNames: (String) -> String = { it }): String {
        val sb = StringBuilder()
        val open = HashSet<Int>() // nodos en el camino actual: un ciclo sale como Clase@hash
        fun put(x: WireValue, child: Int?) {
            if (sb.length > COPY_TEXT_MAX) return
            val n = child?.let { c.nodes.getOrNull(it) }
            when {
                n != null && open.add(child!!) -> {
                    val len = n.arrayLen
                    sb.append(copyName(n.classSig, classNames))
                    if (len != null) sb.append('[').append(len).append(']')
                    sb.append(if (len != null) '[' else '{')
                    n.fields.forEachIndexed { i, f ->
                        if (i > 0) sb.append(", ")
                        if (len == null) sb.append(f.name).append('=')
                        put(f.value, f.child)
                    }
                    if (len != null && n.fields.size < len) sb.append(if (n.fields.isEmpty()) "…" else ", …")
                    sb.append(if (len != null) ']' else '}')
                    open.remove(child!!)
                }
                n != null -> sb.append(value(x, classNames))
                x is WireValue.Obj -> sb.append(simple(classNames(x.classSig))).append("{…}")
                x is WireValue.Arr -> sb.append(copyName(x.classSig, classNames)).append('[').append(x.length).append("][…]")
                else -> sb.append(value(x, classNames))
            }
        }
        put(c.root, c.rootNode)
        return if (sb.length > COPY_TEXT_MAX) sb.substring(0, COPY_TEXT_MAX) + "…" else sb.toString()
    }

    private val PRIMS = mapOf('Z' to "boolean", 'B' to "byte", 'C' to "char", 'S' to "short", 'I' to "int", 'J' to "long", 'F' to "float", 'D' to "double")

    /** Nombre corto de la clase de un nodo de copia; un arreglo primitivo por su tipo (`[I` → `int`, luego `int[10]`). */
    private fun copyName(sig: String, classNames: (String) -> String): String =
        if (sig.length == 2 && sig[0] == '[') PRIMS[sig[1]] ?: sig else simple(classNames(sig))

    /** Valores con formato propio (prefs clave=valor (archivo); sql con ms y resultado); null si no aplica. */
    fun special(d: HookDef?, v: List<WireValue>): String? = when {
        // prefs.remove trae (clave, archivo): no es clave=valor
        d?.category == "prefs" && d.name == "prefs.remove" && v.size == 2 -> plain(v[0]) + " (" + plain(v[1]).substringAfterLast('/') + ")"
        d?.category == "prefs" && v.size == 2 -> plain(v[0]) + "=" + plain(v[1])
        d?.category == "prefs" && v.size == 3 -> plain(v[0]) + "=" + plain(v[1]) + " (" + plain(v[2]).substringAfterLast('/') + ")"
        // sql, argumentos (o null), duración en ms (double; <?> si lanzó), resultado ok|threw
        d?.category == "sql" && d.name.endsWith("exec") && v.size == 4 ->
            plain(v[0]) + (if (v[1] !is WireValue.Null) " " + plain(v[1]) else "") + " " + sqlMs(v[2]) + " " + sqlOutcome(v[3])
        else -> null
    }

    /** Los controles (salto de línea, etc.) de cadenas de la app no deben partir ni falsear líneas del dump. */
    fun escape(t: String): String {
        val o = StringBuilder(t.length)
        for (ch in t) when {
            ch == '\n' -> o.append("\\n")
            ch == '\r' -> o.append("\\r")
            ch == '\t' -> o.append("\\t")
            ch < ' ' || ch == '\u007f' -> o.append("\\u%04x".format(ch.code))
            else -> o.append(ch)
        }
        return o.toString()
    }

    private fun sqlMs(v: WireValue): String = when (v) {
        is WireValue.DoubleV -> String.format(java.util.Locale.ROOT, "%.2f ms", v.v)
        is WireValue.FloatV -> String.format(java.util.Locale.ROOT, "%.2f ms", v.v.toDouble())
        is WireValue.IntV -> "${v.v} ms"
        is WireValue.LongV -> "${v.v} ms"
        else -> "<?>"
    }

    private fun sqlOutcome(v: WireValue): String = when ((v as? WireValue.Str)?.text) {
        "ok" -> "ok"
        "threw" -> "lanzó excepción"
        else -> plain(v)
    }

    private fun plain(v: WireValue) = if (v is WireValue.Str) v.text + if (v.truncated) "…" else "" else value(v)

    /** [classNames]: firma de clase cruda → la que se muestra (p. ej. desofuscada con el mapping). */
    fun value(v: WireValue, classNames: (String) -> String = { it }): String = when (v) {
        WireValue.Void -> ""
        WireValue.Null -> "null"
        is WireValue.IntV -> v.v.toString()
        is WireValue.LongV -> v.v.toString()
        is WireValue.FloatV -> v.v.toString()
        is WireValue.DoubleV -> v.v.toString()
        is WireValue.BoolV -> v.v.toString()
        is WireValue.CharV -> "'" + v.v + "'"
        is WireValue.Str -> "\"" + v.text + "\"" + if (v.truncated) "…" else ""
        is WireValue.Obj -> simple(classNames(v.classSig)) + "@" + Integer.toHexString(v.hash)
        is WireValue.Arr -> simple(classNames(v.classSig)) + "[" + v.length + "]@" + Integer.toHexString(v.hash)
        is WireValue.Boxed -> value(v.value, classNames)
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
