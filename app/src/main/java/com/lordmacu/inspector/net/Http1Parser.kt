package com.lordmacu.inspector.net

/** Contrato común de los decodificadores por conexión. Nunca lanzan: ante un flujo incoherente ponen `broken`. */
internal interface ConnDecoder {
    val broken: Boolean
    /** [missing]: bytes que el agente recortó tras [bytes] (origLen - recibidos; 0 = desconocido). */
    fun feed(outgoing: Boolean, bytes: ByteArray, ts: Long, truncated: Boolean, missing: Long = 0): List<NetItem>
    /** Emite lo que quede abierto como truncado y libera recursos. */
    fun close(): List<NetItem>
    /** Copia (sin cerrar) de los streams gRPC aún abiertos, como truncados; solo h2 la implementa. */
    fun flushOpenGrpc(): List<NetItem> = emptyList()
    /** Bytes recibidos que no llegaron a decodificarse (para volcarlos como crudos). */
    fun leftover(): List<Pair<Boolean, ByteArray>>
}

/**
 * Parser incremental HTTP/1.x de una conexión: petición (saliente) y respuesta (entrante)
 * se emparejan en orden. Tras `101 Switching Protocols` + `Upgrade: websocket` pasa a WebSocket.
 */
internal class Http1Parser(private val connId: Long, private val tls: Boolean) : ConnDecoder {
    private class Msg(val startLine: String, val headers: Headers, val startTs: Long)

    private enum class St { HEAD, FIXED, CHUNK_SIZE, CHUNK_DATA, CHUNK_CRLF, TRAILERS, UNTIL_CLOSE }

    private class Req(val method: String, val url: String, val headers: Headers, val startTs: Long) {
        var body: ByteArray = ByteArray(0)
        var endTs = startTs
        var done = false
        var truncated = false
    }

    private inner class Side(val isReq: Boolean) {
        val buf = Buf()
        var st = St.HEAD
        var msg: Msg? = null
        var cur: Req? = null
        val body = CappedOut(NetLimits.MAX_BODY)
        var remaining = 0L
        var bufTs = 0L
        var held = false
        var scanned = 0
        val trailers = ArrayList<Pair<String, String>>()
        /** El mensaje en curso perdió bytes recortados (se saltaron): sale truncado. */
        var cut = false
    }

    override var broken = false
        private set

    private val req = Side(true)
    private val resp = Side(false)
    private val pending = ArrayDeque<Req>()
    private var wsOut: WebSocketDecoder? = null
    private var wsIn: WebSocketDecoder? = null
    private var gap = false
    private var lastTs = 0L
    private val crlf = "\r\n".toByteArray()
    private val crlf2 = "\r\n\r\n".toByteArray()
    private val hexSize = Regex("[0-9a-fA-F]{1,8}")

    override fun feed(outgoing: Boolean, bytes: ByteArray, ts: Long, truncated: Boolean, missing: Long): List<NetItem> {
        val out = ArrayList<NetItem>()
        if (broken) return out
        lastTs = ts
        val wo = wsOut
        if (wo != null) {
            val d = if (outgoing) wo else wsIn!!
            out += d.feed(bytes, ts, truncated)
            if (d.broken) broken = true
            return out
        }
        val side = if (outgoing) req else resp
        if (side.buf.size == 0) side.bufTs = ts
        side.buf.append(bytes)
        process(side, ts, out)
        if (req.held && req.buf.size > NetLimits.MAX_HEAD) broken = true
        if (truncated && !broken && !skipCut(side, missing, ts, out)) { gap = true; broken = true }
        return out
    }

    /**
     * Hueco de [missing] bytes conocidos dentro de un cuerpo con Content-Length (o hasta el cierre): se saltan, el
     * mensaje sale truncado y la conexión keep-alive sigue en sincronía. false = no es seguro (cabecera, chunked...).
     */
    private fun skipCut(s: Side, missing: Long, ts: Long, out: MutableList<NetItem>): Boolean {
        if (missing <= 0 || s.msg == null || s.buf.size != 0) return false
        when {
            s.st == St.UNTIL_CLOSE -> s.cut = true
            s.st == St.FIXED && s.remaining >= missing -> {
                s.cut = true
                s.remaining -= missing
                if (s.remaining == 0L) { finish(s, ts, out, true); process(s, ts, out) }
            }
            s.st == St.CHUNK_DATA && s.remaining >= missing -> {
                s.cut = true
                s.remaining -= missing
                if (s.remaining == 0L) s.st = St.CHUNK_CRLF
            }
            else -> return false
        }
        return true
    }

    private fun process(side: Side, ts: Long, out: MutableList<NetItem>) {
        while (!broken && wsOut == null && !side.held && step(side, ts, out)) { /* sigue */ }
    }

    /** Avanza un paso; devuelve true si puede seguir. */
    private fun step(s: Side, ts: Long, out: MutableList<NetItem>): Boolean {
        when (s.st) {
            St.HEAD -> return head(s, ts, out)
            St.FIXED -> {
                if (s.buf.size == 0) return false
                val n = minOf(s.buf.size.toLong(), s.remaining).toInt()
                writeBody(s, s.buf.take(n))
                s.remaining -= n
                if (s.remaining == 0L) finish(s, ts, out, false)
                return true
            }
            St.UNTIL_CLOSE -> {
                if (s.buf.size == 0) return false
                writeBody(s, s.buf.takeAll())
                return false
            }
            St.CHUNK_SIZE -> {
                val i = s.buf.indexOf(crlf)
                if (i < 0) {
                    if (s.buf.size > 1024) broken = true
                    return false
                }
                val line = String(s.buf.peek(i), Charsets.ISO_8859_1).trim().substringBefore(';').trim()
                if (!hexSize.matches(line)) { broken = true; return false }
                s.buf.drop(i + 2)
                val size = line.toLong(16)
                if (size == 0L) s.st = St.TRAILERS else { s.remaining = size; s.st = St.CHUNK_DATA }
                return true
            }
            St.CHUNK_DATA -> {
                if (s.buf.size == 0) return false
                val n = minOf(s.buf.size.toLong(), s.remaining).toInt()
                writeBody(s, s.buf.take(n))
                s.remaining -= n
                if (s.remaining == 0L) s.st = St.CHUNK_CRLF
                return true
            }
            St.CHUNK_CRLF -> {
                if (s.buf.size < 2) return false
                if (s.buf[0] != 13.toByte() || s.buf[1] != 10.toByte()) { broken = true; return false }
                s.buf.drop(2)
                s.st = St.CHUNK_SIZE
                return true
            }
            St.TRAILERS -> {
                val i = s.buf.indexOf(crlf)
                if (i < 0) {
                    if (s.buf.size > NetLimits.MAX_HEAD) broken = true
                    return false
                }
                val line = String(s.buf.take(i + 2), Charsets.ISO_8859_1).trim()
                if (line.isEmpty()) { finish(s, ts, out, false); return true }
                val c = line.indexOf(':')
                if (c > 0) {
                    if (s.trailers.size >= 100) { broken = true; return false }
                    s.trailers.add(line.substring(0, c).trim() to line.substring(c + 1).trim())
                }
                return true
            }
        }
    }

    private fun writeBody(s: Side, b: ByteArray) {
        s.body.write(b)
    }

    private fun head(s: Side, ts: Long, out: MutableList<NetItem>): Boolean {
        // CRLF sobrantes entre mensajes: siempre se descartan, vengan como vengan los chunks
        while (s.buf.size >= 2 && s.buf[0] == 13.toByte() && s.buf[1] == 10.toByte()) { s.buf.drop(2); s.scanned = 0 }
        if (s.buf.size == 0) { s.scanned = 0; return false }
        val end = s.buf.indexOf(crlf2, s.scanned - 3)
        if (end < 0) {
            s.scanned = s.buf.size
            if (s.buf.size > NetLimits.MAX_HEAD) broken = true
            return false
        }
        if (end > NetLimits.MAX_HEAD) { broken = true; return false }
        val head = String(s.buf.peek(end + 4), Charsets.ISO_8859_1)
        val lines = head.trimEnd().split("\r\n")
        val first = lines[0]
        val parts = first.split(' ')
        val valid = if (s.isReq) parts.size >= 3 && parts.last().startsWith("HTTP/1.") && parts[0].isNotEmpty()
        else first.startsWith("HTTP/1.") && parts.getOrNull(1)?.toIntOrNull() != null
        if (!valid) { broken = true; return false }
        val hs = lines.drop(1).mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
        }
        val clRaw = hs.header("content-length")?.trim()
        val cl = clRaw?.toLongOrNull()
        if (clRaw != null && (cl == null || cl < 0)) { broken = true; return false }
        s.buf.drop(end + 4)
        s.scanned = 0
        s.msg = Msg(first, hs, s.bufTs)
        s.body.reset()
        s.trailers.clear()
        val te = hs.header("transfer-encoding")?.lowercase() ?: ""
        val status = if (s.isReq) 0 else parts[1].toInt()
        if (s.isReq) {
            val target = parts[1]
            val host = hs.header("host")
            val url = if (target.startsWith("/") && host != null) "${if (tls) "https" else "http"}://$host$target" else target
            val r = Req(parts[0], url, hs, s.bufTs)
            pending.addLast(r)
            s.cur = r
        }
        val noBody = !s.isReq && (status in 100..199 || status == 204 || status == 304 ||
            pending.firstOrNull()?.method.equals("HEAD", true) ||
            (pending.firstOrNull()?.method.equals("CONNECT", true) && status in 200..299))
        when {
            noBody -> finish(s, ts, out, false)
            te.contains("chunked") -> s.st = St.CHUNK_SIZE
            cl != null -> if (cl == 0L) finish(s, ts, out, false) else { s.remaining = cl; s.st = St.FIXED }
            s.isReq -> finish(s, ts, out, false)
            else -> s.st = St.UNTIL_CLOSE
        }
        return true
    }

    private fun finish(s: Side, ts: Long, out: MutableList<NetItem>, forceTruncated: Boolean) {
        val m = s.msg ?: return
        val body = s.body.toByteArray()
        val overflow = s.body.overflow || s.cut
        s.cut = false
        val headers = m.headers + s.trailers
        s.st = St.HEAD
        s.msg = null
        s.bufTs = ts
        if (s.isReq) {
            val r = s.cur
            if (r != null) {
                r.body = body
                r.endTs = ts
                r.done = true
                r.truncated = overflow || forceTruncated
            }
            s.cur = null
            if (pending.size > 256 || pending.sumOf { it.body.size.toLong() } > 32L shl 20) broken = true
            if (headers.header("upgrade")?.lowercase() == "websocket") s.held = true
        } else {
            val status = m.startLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            if (status in 100..199 && status != 101) return // informativa: no cierra el intercambio
            val r = pending.removeFirstOrNull()
            if (r != null && !r.done && r === req.cur) r.body = req.body.toByteArray() // subida aún en curso
            emit(r, status, headers, body, m.startTs, ts, overflow || forceTruncated || (r != null && !r.done), out)
            when {
                status == 101 && r?.headers?.header("upgrade")?.lowercase() == "websocket" ->
                    switchToWebSocket(headers, out, ts)
                status == 101 -> broken = true // h2c u otro protocolo: ya no es HTTP/1
                r?.method.equals("CONNECT", true) && status in 200..299 -> broken = true // túnel
                req.held -> { req.held = false; process(req, ts, out) }
            }
        }
    }

    private fun emit(r: Req?, status: Int, rh: Headers, rb: ByteArray, start: Long, end: Long, truncated: Boolean, out: MutableList<NetItem>) {
        val q = BodyCodec.process(r?.headers ?: emptyList(), r?.body ?: ByteArray(0))
        val p = BodyCodec.process(rh, rb)
        out += HttpExchange(
            connId, r?.method ?: "", r?.url ?: "", status, r?.headers ?: emptyList(), rh,
            q.body, p.body, r?.startTs ?: start, end,
            truncated || (r?.truncated ?: false) || q.truncated || p.truncated,
            "HTTP/1.1", q.decoded, p.decoded,
        )
    }

    private fun switchToWebSocket(respH: Headers, out: MutableList<NetItem>, ts: Long) {
        val ext = (respH.header("sec-websocket-extensions") ?: "").lowercase()
        val deflate = ext.contains("permessage-deflate")
        val o = WebSocketDecoder(connId, true, deflate, ext.contains("client_no_context_takeover"))
        val i = WebSocketDecoder(connId, false, deflate, ext.contains("server_no_context_takeover"))
        wsOut = o
        wsIn = i
        if (req.buf.size > 0) out += o.feed(req.buf.takeAll(), ts)
        if (resp.buf.size > 0) out += i.feed(resp.buf.takeAll(), ts)
        if (o.broken || i.broken) broken = true
    }

    override fun close(): List<NetItem> {
        val out = ArrayList<NetItem>()
        wsOut?.release()
        wsIn?.release()
        if (wsOut != null) return out
        // respuesta delimitada por cierre: completa; con cuerpo a medias (o con hueco): truncada
        if (resp.msg != null) finish(resp, lastTs, out, gap || resp.st != St.UNTIL_CLOSE)
        if (req.msg != null) finish(req, lastTs, out, true) // conserva el cuerpo parcial de la petición
        while (pending.isNotEmpty()) {
            val r = pending.removeFirst()
            emit(r, 0, emptyList(), ByteArray(0), r.startTs, r.endTs, true, out)
        }
        return out
    }

    override fun leftover(): List<Pair<Boolean, ByteArray>> {
        val l = ArrayList<Pair<Boolean, ByteArray>>()
        val wo = wsOut
        if (wo != null) {
            wo.pending().takeIf { it.isNotEmpty() }?.let { l += true to it }
            wsIn?.pending()?.takeIf { it.isNotEmpty() }?.let { l += false to it }
            return l
        }
        if (req.buf.size > 0) l += true to req.buf.takeAll()
        if (resp.buf.size > 0) l += false to resp.buf.takeAll()
        return l
    }
}
