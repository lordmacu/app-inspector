package com.lordmacu.inspector.net

import java.util.zip.Inflater

/**
 * Decodifica los frames WebSocket de UNA dirección: máscara, fragmentación (con frames de
 * control intercalados) y permessage-deflate (contexto compartido salvo `no_context_takeover`).
 * Si el flujo es incoherente (longitud absurda, hueco del agente, bomba) pone `broken`.
 */
internal class WebSocketDecoder(
    private val connId: Long,
    private val outgoing: Boolean,
    private val deflate: Boolean = false,
    private val noContextTakeover: Boolean = false,
) {
    private val buf = Buf()
    private var inflater: Inflater? = null
    private var fragOpcode = 0
    private var fragCompressed = false
    private val frag = CappedOut(NetLimits.MAX_WS_MESSAGE)
    private val tail = byteArrayOf(0, 0, 0xff.toByte(), 0xff.toByte())

    var broken = false
        private set

    private var stash = ByteArray(0)

    /** Bytes sin entregar: mensaje comprimido que desbordó, fragmentos acumulados y frame a medias. */
    fun pending(): ByteArray {
        val r = stash + frag.toByteArray() + buf.takeAll()
        stash = ByteArray(0)
        frag.reset()
        return r
    }

    fun feed(bytes: ByteArray, ts: Long, truncated: Boolean = false): List<WsMessage> {
        val out = ArrayList<WsMessage>()
        if (broken) return out
        buf.append(bytes)
        while (!broken && buf.size >= 2) {
            val b0 = buf[0].toInt() and 0xff
            val b1 = buf[1].toInt() and 0xff
            val fin = b0 and 0x80 != 0
            val rsv1 = b0 and 0x40 != 0
            val opcode = b0 and 0x0f
            val masked = b1 and 0x80 != 0
            var len = (b1 and 0x7f).toLong()
            var off = 2
            if (len == 126L) {
                if (buf.size < 4) break
                len = (((buf[2].toInt() and 0xff) shl 8) or (buf[3].toInt() and 0xff)).toLong()
                off = 4
            } else if (len == 127L) {
                if (buf.size < 10) break
                len = 0
                for (k in 2..9) len = (len shl 8) or (buf[k].toLong() and 0xff)
                off = 10
            }
            if (len < 0 || len > NetLimits.MAX_WS_MESSAGE) { broken = true; break }
            val maskLen = if (masked) 4 else 0
            if (buf.size < off + maskLen + len) break
            val key = ByteArray(maskLen) { buf[off + it] }
            buf.drop(off + maskLen)
            val payload = buf.take(len.toInt())
            if (masked) for (k in payload.indices) payload[k] = (payload[k].toInt() xor key[k and 3].toInt()).toByte()
            handle(fin, rsv1, opcode, payload, ts, out)
        }
        if (truncated) broken = true
        return out
    }

    private fun handle(fin: Boolean, rsv1: Boolean, opcode: Int, payload: ByteArray, ts: Long, out: MutableList<WsMessage>) {
        if (opcode >= 8) { // control: nunca fragmentado ni comprimido; puede ir dentro de un mensaje fragmentado
            out += WsMessage(connId, outgoing, opcode, null, payload, ts)
            return
        }
        if (opcode != 0) {
            fragOpcode = opcode
            fragCompressed = rsv1 && deflate
            frag.reset()
        }
        frag.write(payload)
        if (frag.overflow) { broken = true; return }
        if (!fin) return
        var data = frag.toByteArray()
        frag.reset()
        if (fragCompressed) {
            val inf = inflater ?: Inflater(true).also { inflater = it }
            try {
                val r = BodyCodec.inflate(inf, data + tail, NetLimits.MAX_WS_MESSAGE)
                if (r.overflow) { broken = true; stash = data; return }
                // un bloque BFINAL deja el inflater terminado: sin reset los siguientes saldrían vacíos
                if (noContextTakeover || inf.finished()) inf.reset()
                if (r.bytes.isNotEmpty() || data.isEmpty()) data = r.bytes
            } catch (_: Exception) {
                inf.reset()
            }
        }
        val text = if (fragOpcode == 1) String(data, Charsets.UTF_8) else null
        out += WsMessage(connId, outgoing, fragOpcode, text, data, ts)
    }

    fun release() {
        inflater?.end()
        inflater = null
    }
}
