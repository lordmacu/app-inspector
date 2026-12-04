package com.lordmacu.inspector.net

import com.lordmacu.inspector.intervene.IvMark

/**
 * Reensambla los fragmentos de cada conexión en orden y los decodifica según el protocolo
 * detectado por contenido (HTTP/2, HTTP/1.1 [+WebSocket] o crudo).
 *
 * Garantía: ninguna excepción sale de [feed] ni de [close]. Si un decodificador falla o declara
 * el flujo incoherente, lo abierto sale como truncado y la conexión pasa a RAW (RawChunk).
 */
class ConnectionAssembler {
    private enum class Mode { UNDECIDED, H1, H2, RAW }

    private class State(val tls: Boolean, val firstTs: Long) {
        var mode = Mode.UNDECIDED
        var decoder: ConnDecoder? = null
        val held = ArrayList<NetChunk>()
        var heldBytes = 0
        var probe = Buf()
        var probeDir: Boolean? = null
        var probeSwitched = false
        /** true = la app es el servidor (el primer fragmento entrante trae la petición o el preface). */
        var flip = false
        var lastTs = firstTs
        /** Llegaron bytes servidos por una regla de red: el próximo HttpExchange lleva la marca. */
        var served = false
    }

    private val conns = HashMap<Long, State>()
    private val ivRules = HashMap<Long, Int>()

    /** IV_EVENT 3 (respuesta de red servida): la regla [ruleId] atendió la conexión [connId] (= `objId`). Antes de los bytes servidos. */
    fun onIvServed(connId: Long, ruleId: Int) {
        if (ivRules.size > 4096) ivRules.clear()
        ivRules[connId] = ruleId
    }

    private companion object { const val NOT_READ = "respuesta original no leída" }

    private val h2Preface = "PRI * HTTP/2.0".toByteArray()
    private val h1Starts = listOf("GET ", "POST ", "PUT ", "HEAD ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE ", "HTTP/1.")
        .map { it.toByteArray() }

    fun connection(connId: Long): Connection? = conns[connId]?.let {
        Connection(connId, it.mode.name.lowercase(), it.tls, it.firstTs)
    }

    fun feed(chunk: NetChunk): List<NetItem> {
        if (chunk.bytes.isEmpty()) return emptyList()
        // El SSL* nativo se reutiliza (malloc) sin evento de cierre: un preface h2 en una conexión h2 ya decidida es una conexión nueva.
        val reused = conns[chunk.connId]?.takeIf { it.mode == Mode.H2 && chunk.bytes.size >= h2Preface.size && h2Preface.indices.all { i -> chunk.bytes[i] == h2Preface[i] } }
        val prev = if (reused != null) close(chunk.connId) else emptyList()
        val st = conns.getOrPut(chunk.connId) { State(chunk.tls, chunk.ts) }
        st.lastTs = chunk.ts
        if (chunk.served) st.served = true
        return prev + mark(chunk.connId, st, feedInner(chunk, st))
    }

    /** Pone la marca de intervención al primer HttpExchange completo que sigue a unos bytes servidos. */
    private fun mark(id: Long, st: State, items: List<NetItem>): List<NetItem> {
        if (!st.served || items.none { it is HttpExchange }) return items
        st.served = false
        var done = false
        return items.map { if (!done && it is HttpExchange) { done = true; it.copy(modified = IvMark(ivRules[id] ?: 0, NOT_READ)) } else it }
    }

    private fun feedInner(chunk: NetChunk, st: State): List<NetItem> {
        val trunc = chunk.truncated || chunk.bytes.size < chunk.origLen
        return when (st.mode) {
            Mode.RAW -> listOf(RawChunk(chunk.connId, chunk.outgoing, chunk.bytes, chunk.ts, trunc))
            Mode.H1, Mode.H2 -> decode(chunk.connId, st) { it.feed(chunk.outgoing != st.flip, chunk.bytes, chunk.ts, trunc, missing(chunk)) }
            Mode.UNDECIDED -> {
                st.held += chunk
                st.heldBytes += chunk.bytes.size
                if (st.probeDir == null) st.probeDir = chunk.outgoing
                if (chunk.outgoing == st.probeDir) st.probe.append(chunk.bytes)
                var decision = detect(st.probe)
                // Un servidor h2 manda su SETTINGS antes de leer el preface: se prueba el otro sentido (una vez).
                if (decision == Mode.RAW && st.probeDir == true && !st.probeSwitched && looksLikeH2Settings(st.probe)) {
                    st.probeSwitched = true
                    st.probeDir = false
                    st.probe.takeAll()
                    st.held.filter { !it.outgoing }.forEach { st.probe.append(it.bytes) }
                    decision = detect(st.probe)
                }
                if (decision == null && st.heldBytes > NetLimits.MAX_UNDECIDED) decision = Mode.RAW
                if (decision != null && decision != Mode.RAW && st.probeDir == false) {
                    st.flip = !startsWith(st.probe, h1Starts.last()) // "HTTP/1." entrante = la app es cliente
                }
                if (decision == null) emptyList() else decide(chunk.connId, st, decision)
            }
        }
    }

    /** Descarta la conexión y devuelve lo que quedara incompleto, marcado como truncado. */
    fun close(connId: Long): List<NetItem> {
        ivRules.remove(connId)
        val st = conns.remove(connId) ?: return emptyList()
        if (st.mode == Mode.UNDECIDED) {
            return st.held.map { RawChunk(connId, it.outgoing, it.bytes, it.ts, it.truncated || it.bytes.size < it.origLen) }
        }
        val d = st.decoder ?: return emptyList()
        val out = ArrayList<NetItem>()
        try { out += d.close() } catch (_: Exception) { }
        try { for ((o, b) in d.leftover()) out += RawChunk(connId, o, b, st.lastTs, true) } catch (_: Exception) { }
        return if (st.flip) out.map(::unflip) else out
    }

    /** Streams gRPC abiertos de todas las conexiones, como truncados y sin cerrar nada (solo para la API de consulta). */
    fun flushOpenGrpc(): List<NetItem> = conns.values.flatMap { st ->
        val out = try { st.decoder?.flushOpenGrpc() ?: emptyList() } catch (_: Exception) { emptyList() }
        if (st.flip) out.map(::unflip) else out
    }

    private inline fun decode(id: Long, st: State, block: (ConnDecoder) -> List<NetItem>): List<NetItem> {
        val d = st.decoder ?: return emptyList()
        val out = ArrayList<NetItem>()
        var failed = false
        try { out += block(d) } catch (_: Exception) { failed = true }
        if (failed || d.broken) out += fallback(id, st, d)
        return if (st.flip) out.map(::unflip) else out
    }

    /** Los decodificadores ven la petición como saliente; devuelve la dirección real de la app. */
    private fun unflip(i: NetItem): NetItem = when (i) {
        is WsMessage -> i.copy(outgoing = !i.outgoing)
        is RawChunk -> i.copy(outgoing = !i.outgoing)
        else -> i
    }

    /** Vuelca lo abierto como truncado, los bytes sin decodificar como crudos, y pasa a RAW. */
    private fun fallback(id: Long, st: State, d: ConnDecoder): List<NetItem> {
        st.mode = Mode.RAW
        st.decoder = null
        val out = ArrayList<NetItem>()
        try { out += d.close() } catch (_: Exception) { }
        try { for ((o, b) in d.leftover()) out += RawChunk(id, o, b, st.lastTs, true) } catch (_: Exception) { }
        return out
    }

    private fun decide(id: Long, st: State, mode: Mode): List<NetItem> {
        st.mode = mode
        val held = st.held.toList()
        st.held.clear()
        st.heldBytes = 0
        st.probe = Buf() // ya decidido: suelta el buffer de detección
        if (mode == Mode.RAW) {
            return held.map { RawChunk(id, it.outgoing, it.bytes, it.ts, it.truncated || it.bytes.size < it.origLen) }
        }
        st.decoder = if (mode == Mode.H2) Http2Decoder(id, st.tls) else Http1Parser(id, st.tls)
        val out = ArrayList<NetItem>()
        for (c in held) {
            val d = st.decoder
            if (d == null) { // el decodificador se rompió a mitad del reenvío: el resto va crudo
                out += RawChunk(id, c.outgoing, c.bytes, c.ts, c.truncated || c.bytes.size < c.origLen)
                continue
            }
            out += decode(id, st) { it.feed(c.outgoing != st.flip, c.bytes, c.ts, c.truncated || c.bytes.size < c.origLen, missing(c)) }
        }
        return out
    }

    /** null = hacen falta más bytes. */
    private fun detect(b: Buf): Mode? {
        var off = 0 // CRLF sobrantes entre mensajes HTTP/1 no cuentan
        while (off < b.size && (b[off] == 13.toByte() || b[off] == 10.toByte())) off++
        if (off == b.size) return if (off > 64) Mode.RAW else null
        val pre = matches(b, h2Preface, off)
        if (pre == 1) return Mode.H2
        var needMore = pre == 0
        for (p in h1Starts) {
            when (matches(b, p, off)) {
                1 -> return Mode.H1
                0 -> needMore = true
            }
        }
        return if (needMore) null else Mode.RAW
    }

    /** Cabecera de frame HTTP/2 SETTINGS (tipo 4) en el stream 0. */
    private fun looksLikeH2Settings(b: Buf): Boolean =
        b.size >= 9 && b[3] == 4.toByte() && (b[5].toInt() and 0x7f) == 0 && b[6] == 0.toByte() && b[7] == 0.toByte() && b[8] == 0.toByte()

    private fun missing(c: NetChunk): Long = (c.origLen - c.bytes.size).coerceAtLeast(0).toLong()

    private fun startsWith(b: Buf, p: ByteArray): Boolean {
        var off = 0
        while (off < b.size && (b[off] == 13.toByte() || b[off] == 10.toByte())) off++
        return matches(b, p, off) == 1
    }

    /** 1 = empieza con p; 0 = es prefijo propio de p (falta más); -1 = no coincide. */
    private fun matches(b: Buf, p: ByteArray, off: Int): Int {
        val n = minOf(b.size - off, p.size)
        for (i in 0 until n) if (b[off + i] != p[i]) return -1
        return if (b.size - off >= p.size) 1 else 0
    }
}
