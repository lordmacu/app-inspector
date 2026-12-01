package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

internal fun cat(vararg parts: ByteArray): ByteArray {
    val o = ByteArrayOutputStream()
    parts.forEach { o.write(it) }
    return o.toByteArray()
}

internal fun gzip(data: ByteArray): ByteArray {
    val o = ByteArrayOutputStream()
    GZIPOutputStream(o).use { it.write(data) }
    return o.toByteArray()
}

/** Cabeceras HPACK como literales sin indexar, sin Huffman. */
internal fun hpackLiterals(hs: List<Pair<String, String>>): ByteArray {
    val o = ByteArrayOutputStream()
    for ((n, v) in hs) {
        o.write(0x00)
        o.write(n.length)
        o.write(n.toByteArray())
        o.write(v.length)
        o.write(v.toByteArray())
    }
    return o.toByteArray()
}

internal fun h2Frame(type: Int, flags: Int, sid: Int, payload: ByteArray): ByteArray {
    val h = byteArrayOf(
        (payload.size ushr 16).toByte(), (payload.size ushr 8).toByte(), payload.size.toByte(),
        type.toByte(), flags.toByte(),
        (sid ushr 24).toByte(), (sid ushr 16).toByte(), (sid ushr 8).toByte(), sid.toByte(),
    )
    return h + payload
}

/** Parte `data` en trozos de tamaño aleatorio (1..maxChunk). */
internal fun randomSplit(data: ByteArray, rnd: Random, maxChunk: Int): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    var i = 0
    while (i < data.size) {
        val n = minOf(data.size - i, 1 + rnd.nextInt(maxChunk))
        out += data.copyOfRange(i, i + n)
        i += n
    }
    return out
}

internal fun wsFrame(opcode: Int, payload: ByteArray, fin: Boolean = true, rsv1: Boolean = false, mask: ByteArray? = null): ByteArray {
    val o = ByteArrayOutputStream()
    o.write((if (fin) 0x80 else 0) or (if (rsv1) 0x40 else 0) or opcode)
    val m = if (mask != null) 0x80 else 0
    when {
        payload.size < 126 -> o.write(m or payload.size)
        payload.size < 65536 -> { o.write(m or 126); o.write(payload.size ushr 8); o.write(payload.size and 0xff) }
        else -> { o.write(m or 127); for (k in 7 downTo 0) o.write((payload.size.toLong() ushr (8 * k)).toInt() and 0xff) }
    }
    if (mask != null) {
        o.write(mask)
        o.write(ByteArray(payload.size) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() })
    } else o.write(payload)
    return o.toByteArray()
}

/** Compresión permessage-deflate: SYNC_FLUSH y sin el trailer 00 00 ff ff. */
internal class WsDeflater(private val reset: Boolean = false) {
    private val d = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    fun compress(data: ByteArray): ByteArray {
        d.setInput(data)
        val o = ByteArrayOutputStream()
        val tmp = ByteArray(4096)
        while (true) {
            val n = d.deflate(tmp, 0, tmp.size, Deflater.SYNC_FLUSH)
            o.write(tmp, 0, n)
            if (n < tmp.size) break
        }
        if (reset) d.reset()
        val r = o.toByteArray()
        check(r.takeLast(4) == listOf<Byte>(0, 0, -1, -1))
        return r.copyOf(r.size - 4)
    }
}
