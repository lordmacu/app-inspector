package com.lordmacu.inspector.net

class HpackException(msg: String) : Exception(msg)

/** Decodificador HPACK (RFC 7541): tabla estática, dinámica y Huffman. */
class HpackDecoder(private var maxTableSize: Int = 4096) {
    /** Tamaños en octetos crudos (RFC 7541 §4.1), no del String ya decodificado. */
    private class Entry(val name: String, val value: String, val nameOctets: Int, val valueOctets: Int) {
        val size get() = nameOctets + valueOctets + 32
    }

    private val dynamic = ArrayList<Entry>() // 0 = más nuevo
    private var dynSize = 0

    fun decode(block: ByteArray): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val r = Reader(block)
        while (r.hasMore()) {
            val b = r.peek()
            when {
                b and 0x80 != 0 -> entry(r.int(7)).let { out += it.name to it.value }
                b and 0x40 != 0 -> {
                    val e = literal(r, 6)
                    insert(e)
                    out += e.name to e.value
                }
                b and 0x20 != 0 -> { // actualización de tamaño de la tabla dinámica
                    maxTableSize = minOf(r.int(5), MAX_TABLE)
                    evict(0)
                }
                else -> literal(r, 4).let { out += it.name to it.value }
            }
        }
        return out
    }

    private fun literal(r: Reader, prefix: Int): Entry {
        val idx = r.int(prefix)
        val name: String
        val nOct: Int
        if (idx == 0) {
            val (s, n) = r.string()
            name = s
            nOct = n
        } else {
            val e = entry(idx)
            name = e.name
            nOct = e.nameOctets
        }
        val (v, vOct) = r.string()
        return Entry(name, v, nOct, vOct)
    }

    private fun entry(i: Int): Entry = when {
        i in 1..STATIC.size -> STATIC_ENTRIES[i - 1]
        i > STATIC.size && i - STATIC.size - 1 < dynamic.size -> dynamic[i - STATIC.size - 1]
        else -> throw HpackException("índice HPACK inválido: $i")
    }

    private fun insert(e: Entry) {
        evict(e.size)
        if (e.size <= maxTableSize) {
            dynamic.add(0, e)
            dynSize += e.size
        }
    }

    private fun evict(extra: Int) {
        while (dynamic.isNotEmpty() && dynSize + extra > maxTableSize) {
            dynSize -= dynamic.removeAt(dynamic.size - 1).size
        }
    }

    private class Reader(val b: ByteArray) {
        var p = 0
        fun hasMore() = p < b.size
        fun peek(): Int {
            if (p >= b.size) throw HpackException("bloque HPACK truncado")
            return b[p].toInt() and 0xff
        }
        fun next(): Int {
            if (p >= b.size) throw HpackException("bloque HPACK truncado")
            return b[p++].toInt() and 0xff
        }
        fun int(prefix: Int): Int {
            val mask = (1 shl prefix) - 1
            val first = next() and mask
            if (first < mask) return first
            var r = first.toLong()
            var shift = 0
            while (true) {
                val x = next()
                r += (x and 0x7f).toLong() shl shift
                if (r > MAX_INT) throw HpackException("entero HPACK fuera de rango")
                if (x and 0x80 == 0) return r.toInt()
                shift += 7
                if (shift > 28) throw HpackException("entero HPACK demasiado largo")
            }
        }
        fun string(): Pair<String, Int> {
            val huff = peek() and 0x80 != 0
            val len = int(7)
            if (len < 0 || len > b.size - p) throw HpackException("cadena HPACK truncada")
            val raw = b.copyOfRange(p, p + len)
            p += len
            val bytes = if (huff) Huffman.decode(raw) else raw
            return String(bytes, Charsets.UTF_8) to bytes.size
        }
    }

    companion object {
        private const val MAX_INT = 1L shl 24
        private const val MAX_TABLE = 1 shl 20

        private val STATIC_ENTRIES: List<Entry> by lazy {
            STATIC.map { Entry(it.first, it.second, it.first.length, it.second.length) }
        }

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
