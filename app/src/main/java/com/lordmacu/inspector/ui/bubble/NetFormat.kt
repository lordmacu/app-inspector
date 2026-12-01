package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.net.Headers
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.WsMessage
import com.lordmacu.inspector.net.header
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue

/** Formateo puro (sin Compose) de la pestaña Red y de Eventos. Todo el texto en español. */
internal object NetFormat {
    fun size(n: Int): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "%.1f MB".format(n / 1048576.0)
    }

    fun hex(b: ByteArray, max: Int = 4096): String {
        val sb = StringBuilder()
        val n = minOf(b.size, max)
        var i = 0
        while (i < n) {
            sb.append("%04x  ".format(i))
            val end = minOf(i + 16, n)
            for (j in i until end) sb.append("%02x ".format(b[j].toInt() and 0xFF))
            for (j in end until i + 16) sb.append("   ")
            sb.append(' ')
            for (j in i until end) { val c = b[j].toInt() and 0xFF; sb.append(if (c in 32..126) c.toChar() else '.') }
            sb.append('\n')
            i += 16
        }
        if (b.size > n) sb.append("… (${b.size - n} bytes más)\n")
        return sb.toString().trimEnd('\n')
    }

    /** JSON con sangría de 2 espacios, o null si el texto no parece JSON balanceado. */
    fun prettyJson(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || !((t.first() == '{' && t.last() == '}') || (t.first() == '[' && t.last() == ']'))) return null
        val sb = StringBuilder()
        var depth = 0
        var inStr = false
        var esc = false
        fun nl() { sb.append('\n'); repeat(depth) { sb.append("  ") } }
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (inStr) {
                sb.append(c)
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else when (c) {
                '"' -> { inStr = true; sb.append(c) }
                '{', '[' -> {
                    val close = if (c == '{') '}' else ']'
                    var k = i + 1
                    while (k < t.length && t[k].isWhitespace()) k++
                    if (k < t.length && t[k] == close) { sb.append(c).append(close); i = k } else {
                        sb.append(c); depth++; nl()
                    }
                }
                '}', ']' -> { depth--; if (depth < 0) return null; nl(); sb.append(c) }
                ',' -> { sb.append(c); nl() }
                ':' -> sb.append(": ")
                else -> if (!c.isWhitespace()) sb.append(c)
            }
            i++
        }
        return if (depth == 0 && !inStr) sb.toString() else null
    }

    private fun looksText(b: ByteArray): Boolean {
        if (b.isEmpty()) return true
        val n = minOf(b.size, 512)
        var bad = 0
        for (i in 0 until n) { val c = b[i].toInt() and 0xFF; if (c < 9 || (c in 14..31) || c == 127) bad++ }
        return bad == 0 && runCatching {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b, 0, n)); true
        }.getOrDefault(true)
    }

    /** Cuerpo legible: protobuf/gRPC decodificado, JSON con sangría, texto, o binario en hex. */
    fun bodyText(headers: Headers, body: ByteArray, decoded: String? = null): String {
        if (decoded != null) return decoded
        if (body.isEmpty()) return "(sin cuerpo)"
        val ct = headers.header("content-type")?.lowercase().orEmpty()
        val isText = ct.contains("json") || ct.startsWith("text/") || ct.contains("xml") ||
            ct.contains("javascript") || ct.contains("x-www-form-urlencoded") || looksText(body)
        if (!isText) return "(binario, ${size(body.size)})\n" + hex(body)
        val s = String(body, Charsets.UTF_8)
        return prettyJson(s) ?: s
    }

    fun wsOpcode(op: Int) = when (op) {
        1 -> "texto"; 2 -> "binario"; 8 -> "cierre"; 9 -> "ping"; 10 -> "pong"; else -> "op$op"
    }

    fun wsText(m: WsMessage): String =
        if (m.opcode == 1 && m.text != null) m.text!! else if (m.bytes.isEmpty()) "" else hex(m.bytes, 256)

    fun duration(startNs: Long, endNs: Long): String {
        val ms = (endNs - startNs) / 1_000_000
        return if (ms < 0) "" else if (ms < 1000) "$ms ms" else "%.1f s".format(ms / 1000.0)
    }

    /** Destino legible de una conexión sin HTTP. */
    fun target(connId: Long) = "conexión #$connId"

    /** Línea de lista para un ítem de red. [tls]: la conexión va cifrada; [ws]: la conexión pasó a WebSocket. */
    fun netLine(item: NetItem, tls: Boolean, ws: Boolean): String {
        val lock = if (tls) "🔒 " else ""
        val badge = if (ws) "[WS] " else ""
        return when (item) {
            is HttpExchange -> {
                val st = if (item.status > 0) item.status.toString() else "…"
                val len = item.respBody.size.takeIf { it > 0 }?.let { " · " + size(it) }.orEmpty()
                val tm = duration(item.startTs, item.endTs).takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                val proto = if (item.protocol != "HTTP/1.1") " · ${item.protocol}" else ""
                lock + badge + item.method + " " + item.url + " " + st + len + tm + proto +
                    if (item.truncated) " · cortado" else ""
            }
            is WsMessage -> lock + "[WS] " + (if (item.outgoing) "↑ " else "↓ ") + wsOpcode(item.opcode) + " " +
                wsText(item).replace('\n', ' ').take(80)
            is RawChunk -> lock + (if (item.outgoing) "↑ " else "↓ ") + "crudo ${size(item.bytes.size)} · " + target(item.connId)
        }
    }

    // ---------------- Eventos ----------------

    private fun plain(v: WireValue): String = when (v) {
        is WireValue.Str -> v.text + if (v.truncated) "…" else ""
        else -> TextFormat.value(v)
    }

    private val PRIO = mapOf(2 to "V", 3 to "D", 4 to "I", 5 to "W", 6 to "E", 7 to "A")

    /** Una línea por evento, con formato propio según la categoría. */
    fun eventLine(h: Hook, defs: Map<Int, HookDef>): String {
        val d = defs[h.hookId] ?: return TextFormat.hookLine(h, defs)
        val v = h.values
        return when (d.category) {
            "log" -> {
                val prio = (v.getOrNull(0) as? WireValue.IntV)?.v
                if (v.size >= 3 && prio != null) "${PRIO[prio] ?: prio}/${plain(v[1])}: ${plain(v[2])}"
                else d.name + " " + v.joinToString(" ") { plain(it) }
            }
            "sql" -> "SQL " + v.firstOrNull()?.let { plain(it) }.orEmpty() +
                if (v.size > 1) "  args=" + v.drop(1).joinToString(", ") { plain(it) } else ""
            "exception" -> d.name + " " + v.joinToString(" · ") { plain(it) }
            "prefs" -> if (v.size == 2) "${d.name} ${plain(v[0])}=${plain(v[1])}" else d.name + " " + v.joinToString(" ") { plain(it) }
            "intent" -> d.name + " " + v.joinToString(" · ") { plain(it) }
            "crypto" -> d.name + " " + v.joinToString(" ") { plain(it) }
            "dexload" -> d.name + " " + v.joinToString(" ") { plain(it) }
            else -> d.name + " " + v.joinToString(" ") { plain(it) }
        }.trimEnd()
    }

    /** Detalle completo: cabecera y cada valor completo (bytes en hex). */
    fun eventDetail(row: com.lordmacu.inspector.store.HookRow, defs: Map<Int, HookDef>, threads: Map<Int, String>): List<String> {
        val h = row.hook
        val d = defs[h.hookId]
        val out = ArrayList<String>()
        out += "#${row.seq} · [${d?.category ?: "?"}] ${d?.name ?: "hook#${h.hookId}"}"
        out += "hilo ${threads[h.tid] ?: "?"} (${h.tid}) · fase ${if (h.phase == 0) "entrada" else "retorno"} · t=${h.ts} ns" +
            if (h.objId != 0L) " · objeto #${h.objId}" else ""
        if (h.values.isEmpty()) out += "(sin valores)"
        h.values.forEachIndexed { i, x ->
            out += when (x) {
                is WireValue.Bytes -> "valor$i = bytes[${x.totalLen}]" + (if (x.truncated) " (cortado por el agente)" else "") +
                    "\n" + hex(x.data)
                is WireValue.Str -> "valor$i = " + x.text + if (x.truncated) "  (cortado por el agente)" else ""
                else -> "valor$i = " + TextFormat.value(x)
            }
        }
        return out
    }
}
