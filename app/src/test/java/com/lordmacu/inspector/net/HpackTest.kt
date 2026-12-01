package com.lordmacu.inspector.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class HpackTest {
    private val example = listOf(":method" to "GET", ":scheme" to "http", ":path" to "/", ":authority" to "www.example.com")

    @Test fun `tabla Huffman es completa y canonica`() {
        val t = Huffman.TABLE
        assertEquals(257, t.size)
        var kraft = 0.0
        for ((_, l) in t) kraft += Math.pow(2.0, -l.toDouble())
        assertEquals(1.0, kraft, 1e-12)
        val order = t.indices.sortedWith(compareBy({ t[it].second }, { it }))
        var code = 0L
        var prevLen = t[order[0]].second
        for ((k, s) in order.withIndex()) {
            val len = t[s].second
            if (k > 0) code = (code + 1) shl (len - prevLen)
            prevLen = len
            assertEquals("símbolo $s", code, t[s].first.toLong() and 0xffffffffL)
        }
    }

    @Test fun `C3 peticiones sin Huffman`() {
        val d = HpackDecoder()
        assertEquals(example, d.decode(hex("8286 8441 0f77 7777 2e65 7861 6d70 6c65 2e63 6f6d")))
        assertEquals(example + ("cache-control" to "no-cache"), d.decode(hex("8286 84be 5808 6e6f 2d63 6163 6865")))
        assertEquals(
            listOf(":method" to "GET", ":scheme" to "https", ":path" to "/index.html", ":authority" to "www.example.com", "custom-key" to "custom-value"),
            d.decode(hex("8287 85bf 400a 6375 7374 6f6d 2d6b 6579 0c63 7573 746f 6d2d 7661 6c75 65")),
        )
    }

    @Test fun `C4 peticiones con Huffman`() {
        val d = HpackDecoder()
        assertEquals(example, d.decode(hex("8286 8441 8cf1 e3c2 e5f2 3a6b a0ab 90f4 ff")))
        assertEquals(example + ("cache-control" to "no-cache"), d.decode(hex("8286 84be 5886 a8eb 1064 9cbf")))
        assertEquals(
            listOf(":method" to "GET", ":scheme" to "https", ":path" to "/index.html", ":authority" to "www.example.com", "custom-key" to "custom-value"),
            d.decode(hex("8287 85bf 4088 25a8 49e9 5ba9 7d7f 8925 a849 e95b b8e8 b4bf")),
        )
    }

    private val date1 = "Mon, 21 Oct 2013 20:13:21 GMT"
    private val loc = "https://www.example.com"

    @Test fun `C5 respuestas sin Huffman con expulsion de la tabla`() {
        val d = HpackDecoder(256)
        assertEquals(
            listOf(":status" to "302", "cache-control" to "private", "date" to date1, "location" to loc),
            d.decode(hex("4803 3330 3258 0770 7269 7661 7465 611d 4d6f 6e2c 2032 3120 4f63 7420 3230 3133 2032 303a 3133 3a32 3120 474d 546e 1768 7474 7073 3a2f 2f77 7777 2e65 7861 6d70 6c65 2e63 6f6d")),
        )
        assertEquals(
            listOf(":status" to "307", "cache-control" to "private", "date" to date1, "location" to loc),
            d.decode(hex("4803 3330 37c1 c0bf")),
        )
        assertEquals(
            listOf(
                ":status" to "200", "cache-control" to "private", "date" to "Mon, 21 Oct 2013 20:13:22 GMT", "location" to loc,
                "content-encoding" to "gzip", "set-cookie" to "foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1",
            ),
            d.decode(hex("88c1 611d 4d6f 6e2c 2032 3120 4f63 7420 3230 3133 2032 303a 3133 3a32 3220 474d 54c0 5a04 677a 6970 7738 666f 6f3d 4153 444a 4b48 514b 425a 584f 5157 454f 5049 5541 5851 5745 4f49 553b 206d 6178 2d61 6765 3d33 3630 303b 2076 6572 7369 6f6e 3d31")),
        )
    }

    @Test fun `C6 respuestas con Huffman`() {
        val d = HpackDecoder(256)
        assertEquals(
            listOf(":status" to "302", "cache-control" to "private", "date" to date1, "location" to loc),
            d.decode(hex("4882 6402 5885 aec3 771a 4b61 96d0 7abe 9410 54d4 44a8 2005 9504 0b81 66e0 82a6 2d1b ff6e 919d 29ad 1718 63c7 8f0b 97c8 e9ae 82ae 43d3")),
        )
        assertEquals(
            listOf(":status" to "307", "cache-control" to "private", "date" to date1, "location" to loc),
            d.decode(hex("4883 640e ffc1 c0bf")),
        )
        val r = d.decode(hex("88c1 6196 d07a be94 1054 d444 a820 0595 040b 8166 e084 a62d 1bff c05a 839b d9ab 77ad 94e7 821d d7f2 e6c7 b335 dfdf cd5b 3960 d5af 2708 7f36 72c1 ab27 0fb5 291f 9587 3160 65c0 03ed 4ee5 b106 3d50 07"))
        assertEquals(
            listOf(
                ":status" to "200", "cache-control" to "private", "date" to "Mon, 21 Oct 2013 20:13:22 GMT", "location" to loc,
                "content-encoding" to "gzip", "set-cookie" to "foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1",
            ),
            r,
        )
        assertTrue(r.size == 6)
    }
}
