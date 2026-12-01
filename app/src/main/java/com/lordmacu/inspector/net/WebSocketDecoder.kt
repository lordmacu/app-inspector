package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Decodifica los frames WebSocket de UNA dirección: máscara, fragmentación y
 * permessage-deflate (con contexto compartido entre mensajes salvo `no_context_takeover`).
 */
internal class WebSocketDecoder(
    private val connId: Long,
    private val outgoing: Boolean,
    private val deflate: Boolean = false,
    private val noContextTakeover: Boolean = false,
) {
    private val buf = Buf()
    private val inflater = Inflater(true)
    private var fragOpcode = 0
    private var fragCompressed = false
    private val frag = ByteArrayOutputStream()
    private val tail = byteArrayOf(0, 0, 0xff.toByte(), 0xff.toByte())

    fun feed(bytes: ByteArray, ts: Long): List<WsMessage> {
        buf.append(bytes)
        val out = ArrayList<WsMessage>()
        while (true) {
            if (buf.size < 2) break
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
            val maskLen = if (masked) 4 else 0
            if (len < 0 || len > Int.MAX_VALUE - 16) { buf.takeAll(); break }
            if (buf.size < off + maskLen + len) break
            val key = ByteArray(maskLen) { buf[off + it] }
            buf.drop(off + maskLen)
            val payload = buf.take(len.toInt())
            if (masked) for (k in payload.indices) payload[k] = (payload[k].toInt() xor key[k and 3].toInt()).toByte()
            handle(fin, rsv1, opcode, payload, ts, out)
        }
        return out
    }

    private fun handle(fin: Boolean, rsv1: Boolean, opcode: Int, payload: ByteArray, ts: Long, out: MutableList<WsMessage>) {
        if (opcode >= 8) { // control: nunca fragmentado ni comprimido
            out += WsMessage(connId, outgoing, opcode, null, payload, ts)
            return
        }
        if (opcode != 0) {
            fragOpcode = opcode
            fragCompressed = rsv1 && deflate
            frag.reset()
        }
        frag.write(payload)
        if (!fin) return
        var data = frag.toByteArray()
        frag.reset()
        if (fragCompressed) {
            data = try {
                val r = BodyCodec.inflate(inflater, data + tail)
                if (noContextTakeover) inflater.reset()
                r
            } catch (_: Exception) {
                inflater.reset()
                data
            }
        }
        val text = if (fragOpcode == 1) String(data, Charsets.UTF_8) else null
        out += WsMessage(connId, outgoing, fragOpcode, text, data, ts)
    }

    fun release() = inflater.end()
}
