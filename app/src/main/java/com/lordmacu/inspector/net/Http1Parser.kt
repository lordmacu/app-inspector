package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream

/** Contrato común de los decodificadores por conexión. */
internal interface ConnDecoder {
    fun feed(outgoing: Boolean, bytes: ByteArray, ts: Long): List<NetItem>
    fun close(): List<NetItem>
}

/**
 * Parser incremental HTTP/1.x de una conexión: petición (saliente) y respuesta (entrante)
 * se emparejan en orden. Tras `101 Switching Protocols` + `Upgrade: websocket` pasa a WebSocket.
 */
internal class Http1Parser(private val connId: Long, private val tls: Boolean) : ConnDecoder {
    private class Msg(val startLine: String, val headers: Headers, val startTs: Long)

    private enum class St { HEAD, FIXED, CHUNK_SIZE, CHUNK_DATA, CHUNK_CRLF, TRAILERS, UNTIL_CLOSE }

    private inner class Side(val isReq: Boolean) {
        val buf = Buf()
        var st = St.HEAD
        var msg: Msg? = null
        val body = ByteArrayOutputStream()
        var remaining = 0L
        var bufTs = 0L
        var held = false
        var trailers: Headers = emptyList()
    }

    private class Req(val method: String, val url: String, val headers: Headers, val body: ByteArray, val startTs: Long, val endTs: Long, val truncated: Boolean)

    private val req = Side(true)
    private val resp = Side(false)
    private val pending = ArrayDeque<Req>()
    private var wsOut: WebSocketDecoder? = null
    private var wsIn: WebSocketDecoder? = null
    private val crlf = "\r\n".toByteArray()
    private val crlf2 = "\r\n\r\n".toByteArray()

    override fun feed(outgoing: Boolean, bytes: ByteArray, ts: Long): List<NetItem> {
        val out = ArrayList<NetItem>()
        if (wsOut != null) {
            val d = if (outgoing) wsOut!! else wsIn!!
            out += d.feed(bytes, ts)
            return out
        }
        val side = if (outgoing) req else resp
        if (side.buf.size == 0) side.bufTs = ts
        side.buf.append(bytes)
        process(side, ts, out)
        return out
    }

    private fun process(side: Side, ts: Long, out: MutableList<NetItem>) {
        while (wsOut == null && !side.held && step(side, ts, out)) { /* sigue */ }
    }

    /** Avanza un paso; devuelve true si consumió algo y puede seguir. */
    private fun step(s: Side, ts: Long, out: MutableList<NetItem>): Boolean {
        when (s.st) {
            St.HEAD -> {
                val end = s.buf.indexOf(crlf2)
                if (end < 0) {
                    // tolera CRLF iniciales sobrantes entre mensajes
                    while (s.buf.size >= 2 && s.buf[0] == 13.toByte() && s.buf[1] == 10.toByte()) s.buf.drop(2)
                    return false
                }
                val head = String(s.buf.take(end + 4), Charsets.ISO_8859_1)
                val lines = head.trimEnd().split("\r\n")
                val hs = lines.drop(1).mapNotNull { l ->
                    val i = l.indexOf(':')
                    if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
                }
                s.msg = Msg(lines[0], hs, s.bufTs)
                s.body.reset()
                s.trailers = emptyList()
                val te = hs.header("transfer-encoding")?.lowercase() ?: ""
                val cl = hs.header("content-length")?.trim()?.toLongOrNull()
                val status = if (s.isReq) 0 else lines[0].split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                val noBody = !s.isReq && (status in 100..199 || status == 204 || status == 304 ||
                    pending.firstOrNull()?.method.equals("HEAD", true))
                when {
                    noBody -> finish(s, ts, out, false)
                    te.contains("chunked") -> s.st = St.CHUNK_SIZE
                    cl != null -> {
                        if (cl == 0L) finish(s, ts, out, false) else { s.remaining = cl; s.st = St.FIXED }
                    }
                    s.isReq -> finish(s, ts, out, false)
                    else -> s.st = St.UNTIL_CLOSE
                }
                return true
            }
            St.FIXED -> {
                if (s.buf.size == 0) return false
                val n = minOf(s.buf.size.toLong(), s.remaining).toInt()
                s.body.write(s.buf.take(n))
                s.remaining -= n
                if (s.remaining == 0L) finish(s, ts, out, false)
                return true
            }
            St.UNTIL_CLOSE -> {
                if (s.buf.size == 0) return false
                s.body.write(s.buf.takeAll())
                return false
            }
            St.CHUNK_SIZE -> {
                val i = s.buf.indexOf(crlf)
                if (i < 0) return false
                val line = String(s.buf.take(i + 2), Charsets.ISO_8859_1).trim().substringBefore(';').trim()
                val size = line.toLongOrNull(16) ?: 0L
                if (size == 0L) s.st = St.TRAILERS else { s.remaining = size; s.st = St.CHUNK_DATA }
                return true
            }
            St.CHUNK_DATA -> {
                if (s.buf.size == 0) return false
                val n = minOf(s.buf.size.toLong(), s.remaining).toInt()
                s.body.write(s.buf.take(n))
                s.remaining -= n
                if (s.remaining == 0L) s.st = St.CHUNK_CRLF
                return true
            }
            St.CHUNK_CRLF -> {
                if (s.buf.size < 2) return false
                s.buf.drop(2)
                s.st = St.CHUNK_SIZE
                return true
            }
            St.TRAILERS -> {
                val i = s.buf.indexOf(crlf)
                if (i < 0) return false
                val line = String(s.buf.take(i + 2), Charsets.ISO_8859_1).trim()
                if (line.isEmpty()) { finish(s, ts, out, false); return true }
                val c = line.indexOf(':')
                if (c > 0) s.trailers = s.trailers + (line.substring(0, c).trim() to line.substring(c + 1).trim())
                return true
            }
        }
    }

    private fun finish(s: Side, ts: Long, out: MutableList<NetItem>, truncated: Boolean) {
        val m = s.msg ?: return
        val body = s.body.toByteArray()
        val headers = m.headers + s.trailers
        s.st = St.HEAD
        s.msg = null
        s.bufTs = ts
        if (s.isReq) {
            val parts = m.startLine.split(' ')
            val method = parts.getOrElse(0) { "" }
            val target = parts.getOrElse(1) { "" }
            val host = headers.header("host")
            val url = if (target.startsWith("/") && host != null) "${if (tls) "https" else "http"}://$host$target" else target
            pending.addLast(Req(method, url, headers, body, m.startTs, ts, truncated))
            val up = headers.header("upgrade")?.lowercase() == "websocket"
            if (up) s.held = true
        } else {
            val status = m.startLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            if (status in 100..199 && status != 101) return // informativa: no cierra el intercambio
            val r = pending.removeFirstOrNull()
            emit(r, status, headers, body, m.startTs, ts, truncated, out)
            if (status == 101 && r?.headers?.header("upgrade")?.lowercase() == "websocket") {
                switchToWebSocket(r.headers, headers, out, ts)
            } else if (req.held) {
                req.held = false
                process(req, ts, out)
            }
        }
    }

    private fun emit(r: Req?, status: Int, rh: Headers, rb: ByteArray, start: Long, end: Long, truncated: Boolean, out: MutableList<NetItem>) {
        val (reqBody, reqDec) = BodyCodec.process(r?.headers ?: emptyList(), r?.body ?: ByteArray(0))
        val (respBody, respDec) = BodyCodec.process(rh, rb)
        out += HttpExchange(
            connId, r?.method ?: "", r?.url ?: "", status, r?.headers ?: emptyList(), rh,
            reqBody, respBody, r?.startTs ?: start, end, truncated || (r?.truncated ?: false),
            "HTTP/1.1", reqDec, respDec,
        )
    }

    private fun switchToWebSocket(reqH: Headers, respH: Headers, out: MutableList<NetItem>, ts: Long) {
        val ext = (respH.header("sec-websocket-extensions") ?: "").lowercase()
        val deflate = ext.contains("permessage-deflate")
        wsOut = WebSocketDecoder(connId, true, deflate, ext.contains("client_no_context_takeover"))
        wsIn = WebSocketDecoder(connId, false, deflate, ext.contains("server_no_context_takeover"))
        if (req.buf.size > 0) out += wsOut!!.feed(req.buf.takeAll(), ts)
        if (resp.buf.size > 0) out += wsIn!!.feed(resp.buf.takeAll(), ts)
    }

    override fun close(): List<NetItem> {
        val out = ArrayList<NetItem>()
        wsOut?.release()
        wsIn?.release()
        if (wsOut != null) return out
        // respuesta delimitada por cierre: completa; con cuerpo a medias: truncada
        if (resp.msg != null) finish(resp, resp.bufTs, out, resp.st != St.UNTIL_CLOSE)
        // petición a medias
        if (req.msg != null) finish(req, req.bufTs, out, true)
        while (pending.isNotEmpty()) {
            val r = pending.removeFirst()
            emit(r, 0, emptyList(), ByteArray(0), r.startTs, r.endTs, true, out)
        }
        return out
    }
}
