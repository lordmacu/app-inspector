package com.lordmacu.inspector.net

class HpackException(msg: String) : Exception(msg)

/** Decodificador HPACK (RFC 7541): tabla estática, dinámica y Huffman. */
class HpackDecoder(private var maxTableSize: Int = 4096) {
    private val dynamic = ArrayList<Pair<String, String>>() // 0 = más nuevo
    private var dynSize = 0

    fun decode(block: ByteArray): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val r = Reader(block)
        while (r.hasMore()) {
            val b = r.peek()
            when {
                b and 0x80 != 0 -> out += entry(r.int(7))
                b and 0x40 != 0 -> {
                    val h = literal(r, 6)
                    insert(h)
                    out += h
                }
                b and 0x20 != 0 -> {
                    maxTableSize = r.int(5)
                    evict(0)
                }
                else -> out += literal(r, 4)
            }
        }
        return out
    }

    private fun literal(r: Reader, prefix: Int): Pair<String, String> {
        val idx = r.int(prefix)
        val name = if (idx == 0) r.string() else entry(idx).first
        return name to r.string()
    }

    private fun entry(i: Int): Pair<String, String> = when {
        i in 1..STATIC.size -> STATIC[i - 1]
        i > STATIC.size && i - STATIC.size - 1 < dynamic.size -> dynamic[i - STATIC.size - 1]
        else -> throw HpackException("índice HPACK inválido: $i")
    }

    private fun entrySize(h: Pair<String, String>) = h.first.toByteArray().size + h.second.toByteArray().size + 32

    private fun insert(h: Pair<String, String>) {
        val sz = entrySize(h)
        evict(sz)
        if (sz <= maxTableSize) {
            dynamic.add(0, h)
            dynSize += sz
        }
    }

    private fun evict(extra: Int) {
        while (dynamic.isNotEmpty() && dynSize + extra > maxTableSize) {
            val l = dynamic.removeAt(dynamic.size - 1)
            dynSize -= entrySize(l)
        }
    }

    private class Reader(val b: ByteArray) {
        var p = 0
        fun hasMore() = p < b.size
        fun peek() = b[p].toInt() and 0xff
        fun next(): Int {
            if (p >= b.size) throw HpackException("bloque HPACK truncado")
            return b[p++].toInt() and 0xff
        }
        fun int(prefix: Int): Int {
            val mask = (1 shl prefix) - 1
            var v = next() and mask
            if (v < mask) return v
            var shift = 0
            while (true) {
                val x = next()
                v += (x and 0x7f) shl shift
                if (x and 0x80 == 0) return v
                shift += 7
                if (shift > 28) throw HpackException("entero HPACK demasiado largo")
            }
        }
        fun string(): String {
            val huff = peek() and 0x80 != 0
            val len = int(7)
            if (p + len > b.size) throw HpackException("cadena HPACK truncada")
            val raw = b.copyOfRange(p, p + len)
            p += len
            return String(if (huff) Huffman.decode(raw) else raw, Charsets.UTF_8)
        }
    }

    companion object {
        val STATIC: List<Pair<String, String>> = listOf(
            ":authority" to "", ":method" to "GET", ":method" to "POST", ":path" to "/",
            ":path" to "/index.html", ":scheme" to "http", ":scheme" to "https", ":status" to "200",
            ":status" to "204", ":status" to "206", ":status" to "304", ":status" to "400",
            ":status" to "404", ":status" to "500", "accept-charset" to "",
            "accept-encoding" to "gzip, deflate", "accept-language" to "", "accept-ranges" to "",
            "accept" to "", "access-control-allow-origin" to "", "age" to "", "allow" to "",
            "authorization" to "", "cache-control" to "", "content-disposition" to "",
            "content-encoding" to "", "content-language" to "", "content-length" to "",
            "content-location" to "", "content-range" to "", "content-type" to "", "cookie" to "",
            "date" to "", "etag" to "", "expect" to "", "expires" to "", "from" to "", "host" to "",
            "if-match" to "", "if-modified-since" to "", "if-none-match" to "", "if-range" to "",
            "if-unmodified-since" to "", "last-modified" to "", "link" to "", "location" to "",
            "max-forwards" to "", "proxy-authenticate" to "", "proxy-authorization" to "",
            "range" to "", "referer" to "", "refresh" to "", "retry-after" to "", "server" to "",
            "set-cookie" to "", "strict-transport-security" to "", "transfer-encoding" to "",
            "user-agent" to "", "vary" to "", "via" to "", "www-authenticate" to "",
        )
    }
}

/** Código Huffman estático de HPACK (RFC 7541, Apéndice B). */
object Huffman {
    // Pares "código hex:longitud en bits" para los símbolos 0..256 (256 = EOS).
    internal val TABLE: Array<Pair<Int, Int>> = (
        "1ff8:13 7fffd8:23 fffffe2:28 fffffe3:28 fffffe4:28 fffffe5:28 fffffe6:28 fffffe7:28 " +
        "fffffe8:28 ffffea:24 3ffffffc:30 fffffe9:28 fffffea:28 3ffffffd:30 fffffeb:28 fffffec:28 " +
        "fffffed:28 fffffee:28 fffffef:28 ffffff0:28 ffffff1:28 ffffff2:28 3ffffffe:30 ffffff3:28 " +
        "ffffff4:28 ffffff5:28 ffffff6:28 ffffff7:28 ffffff8:28 ffffff9:28 ffffffa:28 ffffffb:28 " +
        "14:6 3f8:10 3f9:10 ffa:12 1ff9:13 15:6 f8:8 7fa:11 3fa:10 3fb:10 f9:8 7fb:11 fa:8 16:6 17:6 18:6 " +
        "0:5 1:5 2:5 19:6 1a:6 1b:6 1c:6 1d:6 1e:6 1f:6 5c:7 fb:8 7ffc:15 20:6 ffb:12 3fc:10 " +
        "1ffa:13 21:6 5d:7 5e:7 5f:7 60:7 61:7 62:7 63:7 64:7 65:7 66:7 67:7 68:7 69:7 6a:7 " +
        "6b:7 6c:7 6d:7 6e:7 6f:7 70:7 71:7 72:7 fc:8 73:7 fd:8 1ffb:13 7fff0:19 1ffc:13 3ffc:14 22:6 " +
        "7ffd:15 3:5 23:6 4:5 24:6 5:5 25:6 26:6 27:6 6:5 74:7 75:7 28:6 29:6 2a:6 7:5 " +
        "2b:6 76:7 2c:6 8:5 9:5 2d:6 77:7 78:7 79:7 7a:7 7b:7 7ffe:15 7fc:11 3ffd:14 1ffd:13 ffffffc:28 " +
        "fffe6:20 3fffd2:22 fffe7:20 fffe8:20 3fffd3:22 3fffd4:22 3fffd5:22 7fffd9:23 3fffd6:22 7fffda:23 " +
        "7fffdb:23 7fffdc:23 7fffdd:23 7fffde:23 ffffeb:24 7fffdf:23 ffffec:24 ffffed:24 3fffd7:22 7fffe0:23 " +
        "ffffee:24 7fffe1:23 7fffe2:23 7fffe3:23 7fffe4:23 1fffdc:21 3fffd8:22 7fffe5:23 3fffd9:22 7fffe6:23 " +
        "7fffe7:23 ffffef:24 3fffda:22 1fffdd:21 fffe9:20 3fffdb:22 3fffdc:22 7fffe8:23 7fffe9:23 1fffde:21 " +
        "7fffea:23 3fffdd:22 3fffde:22 fffff0:24 1fffdf:21 3fffdf:22 7fffeb:23 7fffec:23 1fffe0:21 1fffe1:21 " +
        "3fffe0:22 1fffe2:21 7fffed:23 3fffe1:22 7fffee:23 7fffef:23 fffea:20 3fffe2:22 3fffe3:22 3fffe4:22 " +
        "7ffff0:23 3fffe5:22 3fffe6:22 7ffff1:23 3ffffe0:26 3ffffe1:26 fffeb:20 7fff1:19 3fffe7:22 7ffff2:23 " +
        "3fffe8:22 1ffffec:25 3ffffe2:26 3ffffe3:26 3ffffe4:26 7ffffde:27 7ffffdf:27 3ffffe5:26 fffff1:24 1ffffed:25 " +
        "7fff2:19 1fffe3:21 3ffffe6:26 7ffffe0:27 7ffffe1:27 3ffffe7:26 7ffffe2:27 fffff2:24 1fffe4:21 1fffe5:21 " +
        "3ffffe8:26 3ffffe9:26 ffffffd:28 7ffffe3:27 7ffffe4:27 7ffffe5:27 fffec:20 fffff3:24 fffed:20 1fffe6:21 " +
        "3fffe9:22 1fffe7:21 1fffe8:21 7ffff3:23 3fffea:22 3fffeb:22 1ffffee:25 1ffffef:25 fffff4:24 fffff5:24 " +
        "3ffffea:26 7ffff4:23 3ffffeb:26 7ffffe6:27 3ffffec:26 3ffffed:26 7ffffe7:27 7ffffe8:27 7ffffe9:27 7ffffea:27 " +
        "7ffffeb:27 ffffffe:28 7ffffec:27 7ffffed:27 7ffffee:27 7ffffef:27 7fffff0:27 3ffffee:26 3fffffff:30"
        ).trim().split(' ').map {
        val (c, l) = it.split(':')
        c.toLong(16).toInt() to l.toInt()
    }.toTypedArray()

    private val left = ArrayList<Int>()
    private val right = ArrayList<Int>()
    private val sym = ArrayList<Int>()

    init {
        fun node(): Int {
            left += -1
            right += -1
            sym += -1
            return left.size - 1
        }
        node()
        for ((s, cl) in TABLE.withIndex()) {
            var n = 0
            for (bit in cl.second - 1 downTo 0) {
                val one = (cl.first ushr bit) and 1 == 1
                var next = if (one) right[n] else left[n]
                if (next == -1) {
                    next = node()
                    if (one) right[n] = next else left[n] = next
                }
                n = next
            }
            sym[n] = s
        }
    }

    fun decode(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var n = 0
        var bitsSinceSym = 0
        for (byte in data) {
            for (bit in 7 downTo 0) {
                n = if ((byte.toInt() ushr bit) and 1 == 1) right[n] else left[n]
                if (n == -1) throw HpackException("código Huffman inválido")
                bitsSinceSym++
                val s = sym[n]
                if (s >= 0) {
                    if (s == 256) throw HpackException("EOS dentro de cadena Huffman")
                    out.write(s)
                    n = 0
                    bitsSinceSym = 0
                }
            }
        }
        if (bitsSinceSym > 7) throw HpackException("relleno Huffman inválido")
        return out.toByteArray()
    }
}
