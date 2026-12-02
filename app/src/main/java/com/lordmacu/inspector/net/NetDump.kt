package com.lordmacu.inspector.net

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.TextFormat

/**
 * Salida de texto de `InspectorCtl dump --net`: pasa los ganchos de red por [HookToNetChunk] + [ConnectionAssembler]
 * y devuelve líneas en español (`[red] GET https://127.0.0.1:9443/hello → 200 (34 B, 12 ms) HTTP/1.1 TLS 127.0.0.1:9443`).
 * Los ganchos que no son de red (eventos) pasan por [TextFormat.hookLine]. Nunca lanza.
 * Con [headers] (`--headers`), bajo cada intercambio HTTP van sus cabeceras, una por línea: `    > nombre: valor` las
 * del pedido y `    < nombre: valor` las de la respuesta (en HTTP/2 con las pseudo-cabeceras :method, :path...).
 */
class NetDump(private val warn: (String) -> Unit = {}, private val headers: Boolean = false) {
    private val assembler = ConnectionAssembler()
    private val reorder = ChunkReorder<HookToNetChunk.Mapped>(REORDER_NS, { it.chunk.ts }, { it.chunk.connId })
    private val peers = HashMap<Long, HookToNetChunk.Conn>()
    private val tlsConns = HashSet<Long>()
    private val open = LinkedHashSet<Long>()
    private val warned = HashSet<Int>()
    /** Conexiones cuyo socket lleva TLS sin descifrar (el tráfico en claro viene de otra capa): solo se cuentan los bytes. */
    private class Cipher(var out: Long = 0, var inn: Long = 0)
    private val cipher = HashMap<Long, Cipher>()
    private val plain = HashSet<Long>()

    /** Líneas para un gancho; vacío si solo alimentó el ensamblador (aún no hay nada completo que mostrar). */
    fun hook(h: AgentMessage.Hook, defs: Map<Int, AgentMessage.HookDef>): List<String> {
        val def = defs[h.hookId]
        return try {
            if (def == null || def.category != HookToNetChunk.CATEGORY) listOf(TextFormat.hookLine(h, defs)) else net(h, def, defs)
        } catch (e: Exception) {
            warn("red: fallo decodificando un gancho: $e")
            emptyList()
        }
    }

    private fun net(h: AgentMessage.Hook, def: AgentMessage.HookDef, defs: Map<Int, AgentMessage.HookDef>): List<String> {
        HookToNetChunk.conn(h, def)?.let {
            peers[it.connId] = it
            if (it.tls) tlsConns += it.connId
            return listOf(
                TextFormat.escape("[red] conexión #${hex(it.connId)} → ${it.label ?: "destino desconocido"}" + if (it.tls) " TLS" else ""),
            )
        }
        val m = HookToNetChunk.map(h, def, peers[h.objId])
        if (m == null) {
            // Un gancho net que el adaptador no entiende se muestra una vez (como línea de gancho normal).
            return if (!HookToNetChunk.recognizes(def) && warned.add(def.hookId)) listOf(TextFormat.hookLine(h, defs)) else emptyList()
        }
        return reorder.offer(m).flatMap { chunk(it) }
    }

    private fun chunk(m: HookToNetChunk.Mapped): List<String> {
        val c = m.chunk
        // Igual que la pestaña Red: una conexión cuyo primer fragmento (sin marca TLS) parece un registro TLS es el
        // tráfico cifrado del socket; se resume en una línea al final y no pasa por el ensamblador.
        if (c.connId !in plain && c.connId !in cipher) {
            val enc = !c.tls && c.connId !in tlsConns && !m.datagram && com.lordmacu.inspector.ui.bubble.looksLikeTlsRecord(c.bytes)
            if (enc) cipher[c.connId] = Cipher() else plain += c.connId
        }
        cipher[c.connId]?.let { if (c.outgoing) it.out += c.bytes.size else it.inn += c.bytes.size; return emptyList() }
        open += c.connId
        val tls = c.tls || c.connId in tlsConns
        return assembler.feed(if (tls == c.tls) c else c.copy(tls = tls)).flatMap { render(it, tls) }
    }

    /** Fin del dump: lo que quedó a medias sale marcado como cortado. */
    fun finish(): List<String> {
        val out = ArrayList<String>()
        for (m in reorder.flush()) out += chunk(m)
        for (id in open.toList()) {
            try { assembler.close(id).forEach { out += render(it, id in tlsConns, closing = true) } } catch (_: Exception) { }
        }
        open.clear()
        for ((id, c) in cipher) {
            out += TextFormat.escape(
                "[red] cifrado${peers[id]?.label?.let { " $it" } ?: ""} (salida ${c.out} B, entrada ${c.inn} B; TLS sin descifrar en el socket)",
            )
        }
        cipher.clear()
        return out
    }

    private fun render(item: NetItem, tls: Boolean, closing: Boolean = false): List<String> {
        val line = line(item, tls, closing)
        if (!headers || item !is HttpExchange) return listOf(line)
        return listOf(line) + item.reqHeaders.map { headerLine('>', it) } + item.respHeaders.map { headerLine('<', it) }
    }

    /** Una cabecera indentada; controles escapados y valor acotado a [MAX_HEADER] caracteres. */
    private fun headerLine(dir: Char, h: Pair<String, String>): String {
        val v = if (h.second.length > MAX_HEADER) h.second.take(MAX_HEADER) + "…" else h.second
        return TextFormat.escape("    $dir ${h.first}: $v")
    }

    private fun line(item: NetItem, tls: Boolean, closing: Boolean): String {
        val peer = peers[item.connId]?.label
        val tail = (if (tls) " TLS" else "") + (peer?.let { " $it" } ?: "")
        val cut = if (closing) " (cortado al cerrar)" else ""
        return TextFormat.escape(
            when (item) {
                is HttpExchange -> {
                    val ms = (item.endTs - item.startTs) / 1_000_000
                    val ws = if (item.status == 101) " WebSocket" else ""
                    val bodies = buildString {
                        if (item.reqBody.isNotEmpty()) append(" | pedido: ").append(preview(item.reqDecoded?.toByteArray() ?: item.reqBody))
                        if (item.respBody.isNotEmpty()) append(" | respuesta: ").append(preview(item.respDecoded?.toByteArray() ?: item.respBody))
                    }
                    "[red] ${item.method} ${item.url} → ${item.status} (${item.respBody.size} B, $ms ms) ${if (item.protocol == "h2") "HTTP/2" else item.protocol}$ws$tail" +
                        (if (item.truncated) " TRUNCADO" else "") + bodies + cut
                }
                is WsMessage -> {
                    val dir = if (item.outgoing) "saliente" else "entrante"
                    val body = item.text?.let { "\"" + clip(it) + "\"" } ?: preview(item.bytes)
                    "[red] WebSocket $dir ${wsKind(item.opcode)} (${item.bytes.size} B)$tail $body"
                }
                is RawChunk -> {
                    val dir = if (item.outgoing) "saliente" else "entrante"
                    "[red] crudo $dir (${item.bytes.size} B)$tail ${preview(item.bytes)}" + (if (item.truncated) " TRUNCADO" else "") + cut
                }
            },
        )
    }

    private fun wsKind(op: Int) = when (op) {
        1 -> "texto"
        2 -> "binario"
        8 -> "cierre"
        9 -> "ping"
        10 -> "pong"
        else -> "opcode $op"
    }

    private fun clip(s: String) = if (s.length > PREVIEW) s.take(PREVIEW) + "…" else s

    /** Texto si los bytes son casi todo imprimible; si no, los primeros bytes en hex. */
    private fun preview(b: ByteArray): String {
        val n = minOf(b.size, PREVIEW)
        val printable = (0 until n).count { val c = b[it].toInt() and 0xFF; c in 0x20..0x7e || c == 9 || c == 10 || c == 13 }
        if (n > 0 && printable * 10 >= n * 9) {
            return "\"" + String(b, 0, n, Charsets.ISO_8859_1) + "\"" + if (b.size > n) "…" else ""
        }
        val sb = StringBuilder("hex ")
        for (i in 0 until minOf(b.size, 16)) sb.append("%02x".format(b[i].toInt() and 0xFF))
        return sb.toString() + if (b.size > 16) "…" else ""
    }

    private fun hex(v: Long) = java.lang.Long.toHexString(v)

    private companion object {
        const val PREVIEW = 60
        const val MAX_HEADER = 4096
        const val REORDER_NS = 50_000_000L
    }
}
