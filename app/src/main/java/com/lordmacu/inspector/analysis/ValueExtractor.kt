package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

data class ValDoc(val docid: Long, val text: String)

/**
 * Qué valores entran al índice de texto. `docid = (seq << 11) | (src << 9) | role`: src 0 traza (`events.seq`),
 * 1 gancho (`hooks.seq`), 2 red (`hooks.seq` del gancho que completó el intercambio), 3 captura (no se indexa aquí).
 * Roles: 0..249 = índice del argumento/valor, [ROLE_RET] retorno, [ROLE_REQ] pedido HTTP, [ROLE_RESP] respuesta HTTP.
 *
 * Reglas: STRING ≥ 3 caracteres, enteros ≥ 3 cifras, BYTES si ≥ 90 % imprimible (ASCII), BOXED desenvuelto.
 * Cada texto se corta a [MAX_TEXT] caracteres y cada mensaje aporta como mucho [MAX_MSG_TEXT] en total; el tamaño TOTAL
 * del índice de una sesión sigue creciendo con el número de eventos (el tope por sesión es cosa del indexador, Task 3).
 * Los bytes imprimibles se decodifican como UTF-8 (Latin-1 solo si no es UTF-8 válido). Todo es O(tamaño del valor).
 */
object ValueExtractor {
    const val ROLE_RET = 255
    const val ROLE_REQ = 300
    const val ROLE_RESP = 301
    const val MAX_TEXT = 64 * 1024
    const val MAX_MSG_TEXT = 256 * 1024
    private const val MAX_ARGS = 250

    fun docid(seq: Long, src: Int, role: Int): Long = (seq shl 11) or (src.toLong() shl 9) or role.toLong()

    /** (seq, src, role) */
    fun decode(docid: Long): Triple<Long, Int, Int> = Triple(docid shr 11, ((docid shr 9) and 3).toInt(), (docid and 0x1FF).toInt())

    fun fromEvent(seq: Long, m: AgentMessage): List<ValDoc> = when (m) {
        is AgentMessage.Enter -> budget(m.args.take(MAX_ARGS).mapIndexedNotNull { i, v -> doc(seq, 0, i, v) })
        is AgentMessage.Exit -> listOfNotNull(doc(seq, 0, ROLE_RET, m.value))
        else -> emptyList()
    }

    /**
     * Ganchos cuyo RETORNO trae varios valores: índice del que es la salida (los demás son argumentos, rol = su índice).
     * El wire no dice qué es cada valor (HookDef = id + categoría + nombre), así que se fija por nombre, espejo de
     * agent/src/eventhooks.inc. Sin esto el primer valor textual salía como "retorno": la ENTRADA de un Cipher.update o la
     * CLAVE de un prefs.get, y la salida real no se indexaba. Los demás (sql.exec, memcap…) siguen con "el primero".
     */
    private fun exitRetIndex(name: String?, n: Int): Int? = when (name) {
        "crypto.update", "crypto.final" -> n - 1  // {ARG|ARG_BYTES…, RET() | RET_BYTES_FROM_ENTRY}
        "prefs.get" -> 1                          // {ARG(0)=clave, RET()=valor, FIELD(archivo)}
        else -> null
    }

    /** Entrada: un rol por valor (índice). Retorno: el valor es el rol [ROLE_RET] ([name] = HookDef.name, ver [exitRetIndex]). */
    fun fromHook(seq: Long, h: AgentMessage.Hook, name: String? = null): List<ValDoc> {
        if (h.phase != 1) return budget(h.values.take(MAX_ARGS).mapIndexedNotNull { i, v -> doc(seq, 1, i, v) })
        val ri = exitRetIndex(name, h.values.size)?.takeIf { it in h.values.indices && it < MAX_ARGS }
            ?: return h.values.take(MAX_ARGS).mapNotNull { doc(seq, 1, ROLE_RET, it) }.take(1)
        return budget(h.values.take(MAX_ARGS).mapIndexedNotNull { i, v -> doc(seq, 1, if (i == ri) ROLE_RET else i, v) })
    }

    private fun budget(docs: List<ValDoc>): List<ValDoc> {
        var left = MAX_MSG_TEXT
        val out = ArrayList<ValDoc>()
        for (d in docs) { if (left <= 0) break; out += d.copy(text = d.text.take(left)); left -= out.last().text.length }
        return out
    }

    fun fromExchange(seq: Long, x: HttpExchange): List<ValDoc> {
        fun head(h: List<Pair<String, String>>) = h.joinToString("\n") { "${it.first}: ${it.second}" }
        val req = listOfNotNull(x.url, head(x.reqHeaders), x.reqDecoded ?: printable(x.reqBody)).filter { it.isNotEmpty() }
        val resp = listOfNotNull(head(x.respHeaders), x.respDecoded ?: printable(x.respBody)).filter { it.isNotEmpty() }
        return listOfNotNull(
            req.joinToString("\n").takeIf { it.length >= 3 }?.let { ValDoc(docid(seq, 2, ROLE_REQ), it.take(MAX_TEXT)) },
            resp.joinToString("\n").takeIf { it.length >= 3 }?.let { ValDoc(docid(seq, 2, ROLE_RESP), it.take(MAX_TEXT)) },
        )
    }

    /** Texto indexable de un valor, o null si no llega a los mínimos. */
    fun text(v: WireValue, depth: Int = 0): String? = when (v) {
        is WireValue.Str -> v.text.takeIf { it.length >= 3 }
        is WireValue.IntV -> num(v.v.toLong())
        is WireValue.LongV -> num(v.v)
        is WireValue.Boxed -> if (depth < 4) text(v.value, depth + 1) else null
        is WireValue.Bytes -> printable(v.data)?.takeIf { it.length >= 3 }
        else -> null
    }

    private fun num(n: Long): String? = n.toString().takeIf { it.trimStart('-').length >= 3 }

    private fun doc(seq: Long, src: Int, role: Int, v: WireValue): ValDoc? =
        text(v)?.let { ValDoc(docid(seq, src, role), it.take(MAX_TEXT)) }

    /** UTF-8 estricto (se tolera un carácter partido al final por el corte del agente) o, si no, Latin-1; ≥ 90 % imprimible → texto. */
    internal fun printable(b: ByteArray): String? {
        if (b.isEmpty()) return null
        val n = minOf(b.size, MAX_TEXT)
        var text: String? = null
        for (cut in 0..3) {
            if (n - cut <= 0) break
            try {
                text = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(b, 0, n - cut)).toString()
                break
            } catch (_: java.nio.charset.CharacterCodingException) { /* siguiente corte */ }
        }
        val t = text ?: String(b, 0, n, Charsets.ISO_8859_1)
        var ok = 0
        for (c in t) if (c == '\t' || c == '\n' || c == '\r' || (c >= ' ' && c != '\u007f' && c !in '\u0080'..'\u009f' && (text != null || c <= '~'))) ok++
        return if (ok * 10 >= t.length * 9) t else null
    }
}
