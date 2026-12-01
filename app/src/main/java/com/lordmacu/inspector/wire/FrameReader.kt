package com.lordmacu.inspector.wire

import java.io.EOFException
import java.io.InputStream

class FrameReader(private val input: InputStream) {
    /** Devuelve type+payload de la siguiente trama, o null en EOF limpio. */
    fun next(): ByteArray? {
        val h = ByteArray(4)
        if (!fill(h, allowEof = true)) return null
        val len = (h[0].toInt() and 0xFF) or ((h[1].toInt() and 0xFF) shl 8) or
            ((h[2].toInt() and 0xFF) shl 16) or ((h[3].toInt() and 0xFF) shl 24)
        if (len < 1 || len > MAX_FRAME) throw ProtocolException("longitud de trama inválida: $len")
        return ByteArray(len).also { fill(it, allowEof = false) }
    }

    private fun fill(buf: ByteArray, allowEof: Boolean): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) {
                if (allowEof && off == 0) return false
                throw EOFException("trama incompleta")
            }
            off += n
        }
        return true
    }

    private companion object { const val MAX_FRAME = 16 * 1024 * 1024 }
}
