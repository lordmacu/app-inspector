package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream

/** Decodifica una conexión HTTP/2 (ambas direcciones) y produce un [HttpExchange] por stream. */
internal class Http2Decoder(private val connId: Long, private val tls: Boolean) : ConnDecoder {
    private class Stream(val id: Int, val startTs: Long) {
        var reqHeaders: Headers = emptyList()
        var respHeaders: Headers = emptyList()
        val reqBody = ByteArrayOutputStream()
        val respBody = ByteArrayOutputStream()
        var endTs = startTs
        var respEnded = false
        var reqEnded = false
        var emitted = false
    }

    private class Dir {
        val buf = Buf()
        val hpack = HpackDecoder()
        var prefaceDone = false
        var contStream = 0
        var contEnd = false
        var contBlock: ByteArrayOutputStream? = null
    }

    private val dirs = arrayOf(Dir(), Dir()) // 0 = entrante, 1 = saliente
    private val streams = LinkedHashMap<Int, Stream>()
    private var broken = false
    private val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

    override fun feed(outgoing: Boolean, bytes: ByteArray, ts: Long): List<NetItem> {
        if (broken) return emptyList()
        val d = dirs[if (outgoing) 1 else 0]
        d.buf.append(bytes)
        val out = ArrayList<NetItem>()
        try {
            if (outgoing && !d.prefaceDone) {
                if (d.buf.size < preface.size) {
                    if (!d.buf.startsWith(preface.copyOf(d.buf.size))) d.prefaceDone = true else return out
                } else {
                    if (d.buf.startsWith(preface)) d.buf.drop(preface.size)
                    d.prefaceDone = true
                }
            }
            while (d.buf.size >= 9) {
                val len = ((d.buf[0].toInt() and 0xff) shl 16) or ((d.buf[1].toInt() and 0xff) shl 8) or (d.buf[2].toInt() and 0xff)
                if (d.buf.size < 9 + len) break
                val type = d.buf[3].toInt() and 0xff
                val flags = d.buf[4].toInt() and 0xff
                val sid = ((d.buf[5].toInt() and 0x7f) shl 24) or ((d.buf[6].toInt() and 0xff) shl 16) or
                    ((d.buf[7].toInt() and 0xff) shl 8) or (d.buf[8].toInt() and 0xff)
                d.buf.drop(9)
                val payload = d.buf.take(len)
                frame(d, outgoing, type, flags, sid, payload, ts, out)
            }
        } catch (e: HpackException) {
            broken = true
        }
        return out
    }

    private fun stream(id: Int, ts: Long) = streams.getOrPut(id) { Stream(id, ts) }

    private fun frame(d: Dir, outgoing: Boolean, type: Int, flags: Int, sid: Int, p: ByteArray, ts: Long, out: MutableList<NetItem>) {
        when (type) {
            0 -> { // DATA
                val body = stripPadding(p, flags, 0) ?: return
                val s = stream(sid, ts)
                (if (outgoing) s.reqBody else s.respBody).write(body)
                s.endTs = ts
                if (flags and 1 != 0) endStream(s, outgoing, ts, out)
            }
            1 -> { // HEADERS
                val frag = stripPadding(p, flags, if (flags and 0x20 != 0) 5 else 0) ?: return
                if (flags and 0x4 != 0) headers(d, outgoing, sid, frag, flags and 1 != 0, ts, out)
                else {
                    d.contStream = sid
                    d.contEnd = flags and 1 != 0
                    d.contBlock = ByteArrayOutputStream().also { it.write(frag) }
                }
            }
            9 -> { // CONTINUATION
                val blk = d.contBlock ?: return
                blk.write(p)
                if (flags and 0x4 != 0) {
                    d.contBlock = null
                    headers(d, outgoing, d.contStream, blk.toByteArray(), d.contEnd, ts, out)
                }
            }
            3 -> { // RST_STREAM
                val s = streams[sid] ?: return
                s.endTs = ts
                emit(s, truncated = true, out = out)
            }
            5 -> { // PUSH_PROMISE: solo para mantener sincronizada la tabla dinámica
                val frag = stripPadding(p, flags, 4) ?: return
                if (flags and 0x4 != 0) d.hpack.decode(frag)
            }
            else -> {}
        }
    }

    /** Quita el relleno (flag PADDED 0x8) y `skip` bytes iniciales (prioridad / id prometido). */
    private fun stripPadding(p: ByteArray, flags: Int, skip: Int): ByteArray? {
        var start = skip
        var end = p.size
        if (flags and 0x8 != 0) {
            if (p.isEmpty()) return null
            start += 1
            end -= p[0].toInt() and 0xff
        }
        if (start > end) return null
        return p.copyOfRange(start, end)
    }

    private fun headers(d: Dir, outgoing: Boolean, sid: Int, block: ByteArray, endStream: Boolean, ts: Long, out: MutableList<NetItem>) {
        val hs = d.hpack.decode(block)
        val s = stream(sid, ts)
        s.endTs = ts
        if (outgoing) {
            s.reqHeaders = s.reqHeaders + hs
        } else {
            val status = s.respHeaders.header(":status")?.toIntOrNull()
            // 1xx informativas se descartan; un segundo bloque son trailers
            if (s.respHeaders.isEmpty() || (status != null && status in 100..199)) s.respHeaders = hs
            else s.respHeaders = s.respHeaders + hs
        }
        if (endStream) endStream(s, outgoing, ts, out)
    }

    private fun endStream(s: Stream, outgoing: Boolean, ts: Long, out: MutableList<NetItem>) {
        s.endTs = ts
        if (outgoing) s.reqEnded = true else s.respEnded = true
        if (s.reqEnded && s.respEnded) emit(s, false, out)
    }

    private fun emit(s: Stream, truncated: Boolean, out: MutableList<NetItem>) {
        if (s.emitted || (s.reqHeaders.isEmpty() && s.respHeaders.isEmpty())) return
        s.emitted = true
        val method = s.reqHeaders.header(":method") ?: ""
        val path = s.reqHeaders.header(":path") ?: ""
        val auth = s.reqHeaders.header(":authority")
        val scheme = s.reqHeaders.header(":scheme") ?: if (tls) "https" else "http"
        val url = if (auth != null) "$scheme://$auth$path" else path
        val (reqBody, reqDec) = BodyCodec.process(s.reqHeaders, s.reqBody.toByteArray())
        val (respBody, respDec) = BodyCodec.process(s.respHeaders, s.respBody.toByteArray())
        out += HttpExchange(
            connId, method, url, s.respHeaders.header(":status")?.toIntOrNull() ?: 0,
            s.reqHeaders, s.respHeaders, reqBody, respBody, s.startTs, s.endTs,
            truncated || !s.respEnded || !s.reqEnded, "h2", reqDec, respDec,
        )
        streams.remove(s.id)
    }

    override fun close(): List<NetItem> {
        val out = ArrayList<NetItem>()
        for (s in streams.values.toList()) emit(s, true, out)
        return out
    }
}
