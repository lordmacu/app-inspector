package com.lordmacu.inspector.net

/**
 * Reensambla los fragmentos de cada conexión en orden y los decodifica según el protocolo
 * detectado por contenido (HTTP/2, HTTP/1.1 [+WebSocket] o crudo).
 */
class ConnectionAssembler {
    private enum class Mode { UNDECIDED, H1, H2, RAW }

    private class State(val tls: Boolean, val firstTs: Long) {
        var mode = Mode.UNDECIDED
        var decoder: ConnDecoder? = null
        val held = ArrayList<NetChunk>()
        val probe = Buf()
        var probeDir: Boolean? = null
    }

    private val conns = HashMap<Long, State>()

    private val h2Preface = "PRI * HTTP/2.0".toByteArray()
    private val h1Starts = listOf("GET ", "POST ", "PUT ", "HEAD ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE ", "HTTP/1.")
        .map { it.toByteArray() }

    fun connection(connId: Long): Connection? = conns[connId]?.let {
        Connection(connId, it.mode.name.lowercase(), it.tls, it.firstTs)
    }

    fun feed(chunk: NetChunk): List<NetItem> {
        if (chunk.bytes.isEmpty()) return emptyList()
        val st = conns.getOrPut(chunk.connId) { State(chunk.tls, chunk.ts) }
        return when (st.mode) {
            Mode.RAW -> listOf(RawChunk(chunk.connId, chunk.outgoing, chunk.bytes, chunk.ts))
            Mode.H1, Mode.H2 -> st.decoder!!.feed(chunk.outgoing, chunk.bytes, chunk.ts)
            Mode.UNDECIDED -> {
                st.held += chunk
                if (st.probeDir == null) st.probeDir = chunk.outgoing
                if (chunk.outgoing == st.probeDir) st.probe.append(chunk.bytes)
                val decision = detect(st.probe)
                if (decision == null) emptyList() else decide(chunk.connId, st, decision)
            }
        }
    }

    /** Descarta la conexión y devuelve lo que quedara incompleto, marcado como truncado. */
    fun close(connId: Long): List<NetItem> {
        val st = conns.remove(connId) ?: return emptyList()
        if (st.mode == Mode.UNDECIDED) {
            return st.held.map { RawChunk(connId, it.outgoing, it.bytes, it.ts) }
        }
        return st.decoder?.close() ?: emptyList()
    }

    private fun decide(id: Long, st: State, mode: Mode): List<NetItem> {
        st.mode = mode
        val held = st.held.toList()
        st.held.clear()
        if (mode == Mode.RAW) return held.map { RawChunk(id, it.outgoing, it.bytes, it.ts) }
        st.decoder = if (mode == Mode.H2) Http2Decoder(id, st.tls) else Http1Parser(id, st.tls)
        val out = ArrayList<NetItem>()
        for (c in held) out += st.decoder!!.feed(c.outgoing, c.bytes, c.ts)
        return out
    }

    /** null = hacen falta más bytes. */
    private fun detect(b: Buf): Mode? {
        if (matches(b, h2Preface) == 1) return Mode.H2
        var needMore = matches(b, h2Preface) == 0
        for (p in h1Starts) {
            when (matches(b, p)) {
                1 -> return Mode.H1
                0 -> needMore = true
            }
        }
        return if (needMore) null else Mode.RAW
    }

    /** 1 = empieza con p; 0 = es prefijo propio de p (falta más); -1 = no coincide. */
    private fun matches(b: Buf, p: ByteArray): Int {
        val n = minOf(b.size, p.size)
        for (i in 0 until n) if (b[i] != p[i]) return -1
        return if (b.size >= p.size) 1 else 0
    }
}
