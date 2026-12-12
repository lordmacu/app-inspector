package com.lordmacu.inspector.net

private const val MAX_PENDING = 64
private const val MAX_CUT_MARKS = 4096
private const val PENDING_FRAMES = 256
private const val MAX_BUFFERED = 32 shl 20 // tope de memoria retenida por decodificador (cuerpos + DATA huérfanos + CONTINUATION)

/** Decodifica una conexión HTTP/2 (ambas direcciones) y produce un [HttpExchange] por stream. */
internal class Http2Decoder(private val connId: Long, private val tls: Boolean) : ConnDecoder {
    private class Stream(val id: Int, val startTs: Long) {
        var reqHeaders: Headers = emptyList()
        var respHeaders: Headers = emptyList()
        val reqBody = CappedOut(NetLimits.MAX_BODY)
        val respBody = CappedOut(NetLimits.MAX_BODY)
        var endTs = startTs
        var respEnded = false
        var reqEnded = false
    }

    private class Dir {
        val buf = Buf()
        val hpack = HpackDecoder()
        var prefaceDone = false
        var contStream = 0
        var contEnd = false
        var contDiscard = false
        var contBlock: java.io.ByteArrayOutputStream? = null
        var maxFrame = NetLimits.MAX_H2_FRAME
    }

    private val dirs = arrayOf(Dir(), Dir()) // 0 = entrante, 1 = saliente
    private val streams = LinkedHashMap<Int, Stream>()
    private val closed = LinkedHashSet<Int>()
    private var lastTs = 0L
    private val lost = ArrayList<Pair<Boolean, ByteArray>>()
    private var curFrame: Pair<Boolean, ByteArray>? = null
    private val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

    override var broken = false
        private set

    override fun feed(outgoing: Boolean, bytes: ByteArray, ts: Long, truncated: Boolean, missing: Long): List<NetItem> {
        val out = ArrayList<NetItem>()
        if (broken) return out
        lastTs = ts
        val d = dirs[if (outgoing) 1 else 0]
        d.buf.append(bytes)
        try {
            if (outgoing && !d.prefaceDone) {
                if (d.buf.size < preface.size) {
                    if (!d.buf.startsWith(preface.copyOf(d.buf.size))) d.prefaceDone = true
                    else { if (truncated) broken = true; return out }
                } else {
                    if (d.buf.startsWith(preface)) d.buf.drop(preface.size)
                    d.prefaceDone = true
                }
            }
            pump(d, outgoing, ts, out)
            if (truncated && !broken) {
                if (fillCut(d, missing)) pump(d, outgoing, ts, out) else broken = true // hueco: sin sincronía de frames ni de HPACK
            }
            // Sobre el tope: primero se sueltan los cuerpos más grandes de los streams abiertos (quedan truncados), y el
            // decodificador sigue: varias descargas grandes en paralelo por una sola conexión h2 no deben pasarla a RAW para
            // siempre. Solo rompe si lo que queda (DATA huérfanos, CONTINUATION) sigue sin caber: eso no se puede soltar.
            if (!broken && buffered() > MAX_BUFFERED) shedBodies()
            if (!broken && buffered() > MAX_BUFFERED) broken = true
        } catch (e: HpackException) {
            broken = true
        }
        if (broken) {
            curFrame?.let { lost += it }
            curFrame = null
            for ((i, dd) in dirs.withIndex()) dd.contBlock?.let { lost += (i == 1) to it.toByteArray() }
            for (dd in dirs) dd.contBlock = null
        }
        return out
    }

    private fun shedBodies() {
        val bodies = streams.values.flatMap { listOf(it.reqBody, it.respBody) }.filter { it.size > 0 }.sortedByDescending { it.size }
        for (b in bodies) { if (buffered() <= MAX_BUFFERED) return; b.shed() }
    }

    private fun buffered(): Long {
        var n = 0L
        for (s in streams.values) n += s.reqBody.size + s.respBody.size
        for (l in pending.values) for (x in l) n += x.payload.size
        for (dd in dirs) n += dd.contBlock?.size() ?: 0
        return n
    }

    private fun pump(d: Dir, outgoing: Boolean, ts: Long, out: MutableList<NetItem>) {
        while (!broken && d.buf.size >= 9) {
            val len = ((d.buf[0].toInt() and 0xff) shl 16) or ((d.buf[1].toInt() and 0xff) shl 8) or (d.buf[2].toInt() and 0xff)
            if (len > d.maxFrame) { broken = true; break }
            if (d.buf.size < 9 + len) break
            val type = d.buf[3].toInt() and 0xff
            val flags = d.buf[4].toInt() and 0xff
            val sid = ((d.buf[5].toInt() and 0x7f) shl 24) or ((d.buf[6].toInt() and 0xff) shl 16) or
                ((d.buf[7].toInt() and 0xff) shl 8) or (d.buf[8].toInt() and 0xff)
            val hdr = d.buf.take(9)
            val payload = d.buf.take(len)
            curFrame = outgoing to (hdr + payload)
            frame(d, outgoing, type, flags, sid, payload, ts, out)
            curFrame = null
        }
    }

    /** El recorte cae dentro del payload de un DATA (HPACK no se ve afectado): se rellena con ceros y el stream sale truncado. */
    private fun fillCut(d: Dir, missing: Long): Boolean {
        if (missing <= 0 || d.buf.size < 9 || d.buf[3].toInt() != 0) return false
        val len = ((d.buf[0].toInt() and 0xff) shl 16) or ((d.buf[1].toInt() and 0xff) shl 8) or (d.buf[2].toInt() and 0xff)
        if (missing > 9L + len - d.buf.size) return false
        val sid = ((d.buf[5].toInt() and 0x7f) shl 24) or ((d.buf[6].toInt() and 0xff) shl 16) or
            ((d.buf[7].toInt() and 0xff) shl 8) or (d.buf[8].toInt() and 0xff)
        // un stream ya cerrado no vuelve a emitir (su marca no se borraría nunca); el tope acota los que nunca llegan a abrirse
        if (sid !in closed && cutStreams.size < MAX_CUT_MARKS) cutStreams += sid
        d.buf.append(ByteArray(missing.toInt()))
        return true
    }

    private val cutStreams = HashSet<Int>()

    private fun frame(d: Dir, outgoing: Boolean, type: Int, flags: Int, sid: Int, p: ByteArray, ts: Long, out: MutableList<NetItem>) {
        frames++
        when (type) {
            0 -> { // DATA: solo de streams conocidos (no resucitar streams cerrados)
                val s = streams[sid]
                if (s == null) { // sin HEADERS aún (escrituras de dos hilos invertidas): se retiene, acotado
                    purgePending()
                    if (sid != 0 && sid !in closed && pendingData < MAX_PENDING) {
                        pending.getOrPut(sid) { ArrayList() } += Pend(outgoing, flags, p, ts, frames)
                        pendingData++
                    }
                    return
                }
                data(s, outgoing, flags, p, ts, out)
            }
            1 -> { // HEADERS
                val frag = stripPadding(p, flags, if (flags and 0x20 != 0) 5 else 0) ?: return
                if (flags and 0x4 != 0) headers(d, outgoing, sid, frag, flags and 1 != 0, ts, out)
                else startContinuation(d, sid, flags and 1 != 0, false, frag)
            }
            9 -> { // CONTINUATION
                val blk = d.contBlock ?: return
                blk.write(p)
                if (blk.size() > NetLimits.MAX_BODY) { broken = true; return }
                if (flags and 0x4 != 0) {
                    d.contBlock = null
                    val all = blk.toByteArray()
                    if (d.contDiscard) d.hpack.decode(all) // PUSH_PROMISE: solo mantiene la tabla
                    else headers(d, outgoing, d.contStream, all, d.contEnd, ts, out)
                }
            }
            3 -> { // RST_STREAM
                pending.remove(sid)?.let { pendingData -= it.size }
                val s = streams[sid] ?: return
                s.endTs = ts
                emit(s, true, out)
            }
            4 -> { // SETTINGS: solo MAX_FRAME_SIZE (del par hacia el otro sentido)
                if (flags and 1 != 0) return
                var i = 0
                while (i + 6 <= p.size) {
                    val id = ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)
                    val v = ((p[i + 2].toLong() and 0xff) shl 24) or ((p[i + 3].toLong() and 0xff) shl 16) or
                        ((p[i + 4].toLong() and 0xff) shl 8) or (p[i + 5].toLong() and 0xff)
                    if (id == 5 && v > 16384) {
                        val other = if (d === dirs[0]) dirs[1] else dirs[0]
                        other.maxFrame = maxOf(other.maxFrame, minOf(v, NetLimits.MAX_H2_FRAME_HARD.toLong()).toInt())
                    }
                    i += 6
                }
            }
            5 -> { // PUSH_PROMISE: solo para mantener sincronizada la tabla dinámica
                val frag = stripPadding(p, flags, 4) ?: return
                if (flags and 0x4 != 0) d.hpack.decode(frag)
                else startContinuation(d, sid, false, true, frag)
            }
            else -> {}
        }
    }

    private class Pend(val outgoing: Boolean, val flags: Int, val payload: ByteArray, val ts: Long, val at: Int)

    private var frames = 0

    private val pending = HashMap<Int, ArrayList<Pend>>()
    private var pendingData = 0

    /** Un DATA huérfano que no vio sus HEADERS en [PENDING_FRAMES] frames se descarta (no ocupa su lugar para siempre). */
    private fun purgePending() {
        val it = pending.values.iterator()
        while (it.hasNext()) {
            val l = it.next()
            val before = l.size
            l.removeAll { frames - it.at > PENDING_FRAMES }
            pendingData -= before - l.size
            if (l.isEmpty()) it.remove()
        }
    }

    private fun data(s: Stream, outgoing: Boolean, flags: Int, p: ByteArray, ts: Long, out: MutableList<NetItem>) {
        val body = stripPadding(p, flags, 0) ?: return
        (if (outgoing) s.reqBody else s.respBody).write(body)
        s.endTs = ts
        if (flags and 1 != 0) endStream(s, outgoing, ts, out)
    }

    private fun startContinuation(d: Dir, sid: Int, end: Boolean, discard: Boolean, frag: ByteArray) {
        d.contStream = sid
        d.contEnd = end
        d.contDiscard = discard
        d.contBlock = java.io.ByteArrayOutputStream().also { it.write(frag) }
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
        val hs = d.hpack.decode(block) // siempre: mantiene la tabla dinámica aunque el stream no nos interese
        var s = streams[sid]
        if (s == null) {
            if (sid in closed || sid == 0) return
            if (streams.size >= NetLimits.MAX_STREAMS) { broken = true; return }
            s = Stream(sid, ts)
            streams[sid] = s
        }
        s.endTs = ts
        if (outgoing) {
            s.reqHeaders = s.reqHeaders + hs
        } else {
            val status = s.respHeaders.header(":status")?.toIntOrNull()
            // 1xx informativas se descartan; un segundo bloque son trailers
            if (s.respHeaders.isEmpty() || (status != null && status in 100..199)) s.respHeaders = hs
            else s.respHeaders = s.respHeaders + hs
        }
        pending.remove(sid)?.let { l -> pendingData -= l.size; l.forEach { data(s, it.outgoing, it.flags, it.payload, it.ts, out) } }
        if (endStream) endStream(s, outgoing, ts, out)
    }

    private fun endStream(s: Stream, outgoing: Boolean, ts: Long, out: MutableList<NetItem>) {
        s.endTs = ts
        if (outgoing) s.reqEnded = true else s.respEnded = true
        // Aceptable con truncated=false: el trailer grpc-status marca la llamada como completa (la mitad del cliente ya no aporta nada).
        // gRPC: el trailer del servidor cierra la llamada aunque el cliente no haya cerrado su mitad (streams largos como Firestore Listen)
        if (!outgoing && !s.reqEnded && s.respHeaders.header("content-type")?.lowercase()?.startsWith("application/grpc") == true) s.reqEnded = true
        if (s.reqEnded && s.respEnded) emit(s, false, out)
    }

    private fun emit(s: Stream, truncated: Boolean, out: MutableList<NetItem>) {
        streams.remove(s.id)
        closed.add(s.id)
        if (closed.size > 4096) closed.remove(closed.first())
        build(s, truncated, out)
        cutStreams.remove(s.id)  // build ya lo leyó; sin esto el conjunto crece toda la vida de la conexión
    }

    private fun isGrpc(s: Stream) =
        (s.respHeaders.header("content-type") ?: s.reqHeaders.header("content-type"))?.lowercase()?.startsWith("application/grpc") == true

    /** Instantánea truncada de los streams gRPC abiertos, sin cerrarlos (h2 normal y el resto no se tocan). */
    override fun flushOpenGrpc(): List<NetItem> {
        val out = ArrayList<NetItem>()
        for (s in streams.values) if (isGrpc(s)) build(s, true, out)
        return out
    }

    private fun build(s: Stream, truncated: Boolean, out: MutableList<NetItem>) {
        if (s.reqHeaders.isEmpty() && s.respHeaders.isEmpty()) return
        val method = s.reqHeaders.header(":method") ?: ""
        val path = s.reqHeaders.header(":path") ?: ""
        val auth = s.reqHeaders.header(":authority")
        val scheme = s.reqHeaders.header(":scheme") ?: if (tls) "https" else "http"
        val url = if (auth != null) "$scheme://$auth$path" else path
        val q = BodyCodec.process(s.reqHeaders, s.reqBody.toByteArray())
        val p = BodyCodec.process(s.respHeaders, s.respBody.toByteArray())
        out += HttpExchange(
            connId, method, url, s.respHeaders.header(":status")?.toIntOrNull() ?: 0,
            s.reqHeaders, s.respHeaders, q.body, p.body, s.startTs, s.endTs,
            truncated || s.id in cutStreams || !s.respEnded || !s.reqEnded || s.reqBody.overflow || s.respBody.overflow || q.truncated || p.truncated,
            "h2", q.decoded, p.decoded, streamId = s.id,
        )
    }

    override fun close(): List<NetItem> {
        val out = ArrayList<NetItem>()
        for (s in streams.values.toList()) emit(s, true, out)
        return out
    }

    override fun leftover(): List<Pair<Boolean, ByteArray>> {
        val l = ArrayList<Pair<Boolean, ByteArray>>()
        l += lost
        lost.clear()
        if (dirs[1].buf.size > 0) l += true to dirs[1].buf.takeAll()
        if (dirs[0].buf.size > 0) l += false to dirs[0].buf.takeAll()
        return l
    }
}
