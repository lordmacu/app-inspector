package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream

/** Codificador HPACK mínimo para tests: índices, literales con indexación, Huffman. */
internal object HpackEnc {
    fun int(o: ByteArrayOutputStream, prefix: Int, flags: Int, v: Int) {
        val mask = (1 shl prefix) - 1
        if (v < mask) { o.write(flags or v); return }
        o.write(flags or mask)
        var r = v - mask
        while (r >= 128) { o.write((r and 0x7f) or 0x80); r = r ushr 7 }
        o.write(r)
    }

    fun huffman(s: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        var acc = 0L
        var bits = 0
        for (b in s) {
            val (code, len) = Huffman.TABLE[b.toInt() and 0xff]
            acc = (acc shl len) or (code.toLong() and ((1L shl len) - 1))
            bits += len
            while (bits >= 8) { o.write(((acc ushr (bits - 8)) and 0xff).toInt()); bits -= 8 }
        }
        if (bits > 0) o.write((((acc shl (8 - bits)) or ((1L shl (8 - bits)) - 1)) and 0xff).toInt())
        return o.toByteArray()
    }

    fun string(o: ByteArrayOutputStream, s: String, huff: Boolean) {
        val raw = s.toByteArray()
        if (huff) { val h = huffman(raw); int(o, 7, 0x80, h.size); o.write(h) }
        else { int(o, 7, 0, raw.size); o.write(raw) }
    }

    /** Literal con indexación incremental y nombre nuevo. */
    fun literalIncr(o: ByteArrayOutputStream, name: String, value: String, huff: Boolean) {
        o.write(0x40); string(o, name, huff); string(o, value, huff)
    }

    /** Literal con indexación incremental y nombre por índice. */
    fun literalIncrIdx(o: ByteArrayOutputStream, idx: Int, value: String, huff: Boolean) {
        int(o, 6, 0x40, idx); string(o, value, huff)
    }

    fun indexed(o: ByteArrayOutputStream, idx: Int) = int(o, 7, 0x80, idx)
}
