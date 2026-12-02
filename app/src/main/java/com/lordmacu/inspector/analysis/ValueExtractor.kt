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
 * Cada texto se corta a [MAX_TEXT] caracteres (el índice no crece sin tope). Todo es O(tamaño del valor).
 */
object ValueExtractor {
    const val ROLE_RET = 255
    const val ROLE_REQ = 300
    const val ROLE_RESP = 301
    const val MAX_TEXT = 64 * 1024
    private const val MAX_ARGS = 250

    fun docid(seq: Long, src: Int, role: Int): Long = (seq shl 11) or (src.toLong() shl 9) or role.toLong()

    /** (seq, src, role) */
    fun decode(docid: Long): Triple<Long, Int, Int> = Triple(docid shr 11, ((docid shr 9) and 3).toInt(), (docid and 0x1FF).toInt())

    fun fromEvent(seq: Long, m: AgentMessage): List<ValDoc> = when (m) {
        is AgentMessage.Enter -> m.args.take(MAX_ARGS).mapIndexedNotNull { i, v -> doc(seq, 0, i, v) }
        is AgentMessage.Exit -> listOfNotNull(doc(seq, 0, ROLE_RET, m.value))
        else -> emptyList()
    }

    /** Entrada: un rol por valor (índice). Retorno: el valor es el rol [ROLE_RET]. */
    fun fromHook(seq: Long, h: AgentMessage.Hook): List<ValDoc> =
        if (h.phase == 1) h.values.take(MAX_ARGS).mapNotNull { doc(seq, 1, ROLE_RET, it) }.take(1)
        else h.values.take(MAX_ARGS).mapIndexedNotNull { i, v -> doc(seq, 1, i, v) }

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

    /** ASCII imprimible (más tab/CR/LF) ≥ 90 % → texto; si no, null. */
    internal fun printable(b: ByteArray): String? {
        if (b.isEmpty()) return null
        val n = minOf(b.size, MAX_TEXT)
        var ok = 0
        for (i in 0 until n) { val c = b[i].toInt() and 0xFF; if (c in 0x20..0x7E || c == 9 || c == 10 || c == 13) ok++ }
        return if (ok * 10 >= n * 9) String(b, 0, n, Charsets.ISO_8859_1) else null
    }
}
