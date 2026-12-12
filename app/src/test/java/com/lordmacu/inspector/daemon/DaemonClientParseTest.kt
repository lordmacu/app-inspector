package com.lordmacu.inspector.daemon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonClientParseTest {
    private val c = DaemonClient.Companion
    private fun fails(f: () -> Unit) = try { f(); false } catch (_: RuntimeException) { true }

    @Test fun hwbp() {
        val xs = (0..30).joinToString(",") { "\"0x${it.toString(16)}\"" }
        val r = c.parseHwbp(listOf("{\"opened\":3,\"of\":4,\"errno\":0}", "{\"tid\":7,\"pc\":\"0x7f00001000\",\"sp\":\"0x7ffe0000\",\"x\":[$xs]}",
            "{\"done\":true,\"hits\":1,\"timedout\":true,\"alive\":true}"))
        assertEquals(3, r.opened); assertEquals(4, r.of); assertEquals(0, r.errno); assertEquals(1, r.hits)
        assertTrue(r.timedout); assertTrue(r.alive)
        assertEquals(1, r.samples.size)
        assertEquals(7, r.samples[0].tid); assertEquals(0x7f00001000L, r.samples[0].pc); assertEquals(0x7ffe0000L, r.samples[0].sp)
        assertEquals(31, r.samples[0].x.size); assertEquals(30L, r.samples[0].x[30])
        val z = c.parseHwbp(listOf("{\"opened\":0,\"of\":2,\"errno\":13}", "{\"done\":true,\"hits\":0,\"timedout\":false,\"alive\":true}"))
        assertEquals(0, z.opened); assertEquals(13, z.errno); assertTrue(z.samples.isEmpty())
        assertTrue(fails { c.parseHwbp(listOf("{\"opened\":1,\"of\":1,\"errno\":0}")) })
        assertTrue(fails { c.parseHwbp(listOf("{\"opened\":1,\"of\":1,\"errno\":0}", "no json", "{\"done\":true,\"hits\":0,\"timedout\":false,\"alive\":true}")) })
        assertTrue(fails { c.parseHwbp(listOf("{\"opened\":1,\"of\":1,\"errno\":0}", "{\"tid\":1,\"pc\":\"zz\",\"sp\":\"0x1\",\"x\":[]}", "{\"done\":true,\"hits\":0,\"timedout\":false,\"alive\":true}")) })
        assertTrue(fails { c.parseHwbp(listOf("{\"opened\":1,\"of\":1,\"errno\":0}", "{\"hits\":0}")) })
    }

    @Test fun hwbpRetDeref() {
        val r = c.parseHwbp(listOf("{\"opened\":1,\"of\":1,\"errno\":0}",
            "{\"tid\":7,\"pc\":\"0x10\",\"sp\":\"0x20\",\"x\":[\"0x1\"],\"deref\":[{\"at\":\"0x7f00\",\"hex\":\"deadbeef\"},{\"at\":\"0x8\",\"hex\":\"\"}]}",
            "{\"tid\":7,\"pc\":\"0x10\",\"sp\":\"0x20\",\"x\":[\"0x1\"],\"ret\":true}",
            "{\"done\":true,\"hits\":2,\"timedout\":false,\"alive\":true}"))
        assertFalse(r.samples[0].ret); assertEquals(2, r.samples[0].deref.size)
        assertEquals(0x7f00L, r.samples[0].deref[0].at); assertEquals("deadbeef", r.samples[0].deref[0].hex); assertEquals("", r.samples[0].deref[1].hex)
        assertTrue(r.samples[1].ret); assertTrue(r.samples[1].deref.isEmpty())
    }

    @Test fun watchPollPcap() {
        assertEquals("12:hwbp-34.ndjson", c.parseToken("12:hwbp-34.ndjson"))
        assertTrue(fails { c.parseToken("../x") })
        fun b64(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())
        val nd = "{\"opened\":1,\"of\":1,\"errno\":0}\n{\"tid\":1,\"pc\":\"0x1\",\"sp\":\"0x2\",\"x\":[],\"ret\":true}\n"
        val (d0, s0) = c.parsePoll("0 " + b64(nd + "{\"tid\":1,\"pc\"")) // última línea a medio escribir: se ignora
        assertFalse(d0); assertEquals(1, s0.size); assertTrue(s0[0].ret)
        val (d1, s1, rbf1) = c.parsePoll("1 " + b64(nd + "{\"done\":true,\"hits\":1,\"timedout\":false,\"alive\":true}\n"))
        assertTrue(d1); assertEquals(1, s1.size); assertFalse(rbf1)
        // la línea final `done` con retBankFull (banco de bp HW lleno): la vía watch/poll también lo expone
        val (d2, s2, rbf2) = c.parsePoll("1 " + b64(nd + "{\"done\":true,\"hits\":1,\"timedout\":true,\"alive\":true,\"retBankFull\":true}\n"))
        assertTrue(d2 && rbf2); assertEquals(1, s2.size)
        assertTrue(fails { c.parsePoll("2 " + b64(nd)) })
        assertEquals("/data/local/tmp/cap-1.pcap" to 12, c.parsePcap("/data/local/tmp/cap-1.pcap 12"))
        assertTrue(fails { c.parsePcap("cap.pcap 12") }); assertTrue(fails { c.parsePcap("/x") })
    }

    @Test fun watchTailFilterChain() {
        assertEquals(" - -", c.watchTail(null, null))
        assertEquals(" 78323a65713a3230 78303a3265383a303a303a773a383a31", c.watchTail("x2:eq:20", "x0:2e8:0:0:w:8:1"))
        assertEquals(" 78323a65713a3230 -", c.watchTail("x2:eq:20", null))
    }

    @Test fun procs() {
        val r = c.parseProcs("100:1:636f6d2e78,101:100:636f6d2e78") // com.x
        assertEquals(2, r.size); assertEquals("com.x", r[1].name); assertEquals(100, r[1].ppid)
        assertTrue(c.parseProcs("-").isEmpty())
        assertTrue(fails { c.parseProcs("100:1") }); assertTrue(fails { c.parseProcs("x:1:aa") }); assertTrue(fails { c.parseProcs("1:1:abc") })
    }

    @Test fun maps() {
        val m = c.parseMaps("7f00001000:8192:2f6c69622f6c6962632e736f").single() // /lib/libc.so
        assertEquals("libc.so", m.name); assertEquals("/lib/libc.so", m.path); assertEquals(0x7f00001000L, m.base); assertEquals(8192L, m.size)
        assertTrue(c.parseMaps("-").isEmpty())
        assertTrue(fails { c.parseMaps("zz:1:aa") }); assertTrue(fails { c.parseMaps("10:-1:aa") }); assertTrue(fails { c.parseMaps("10:1") })
    }

    @Test fun regions() {
        val ok = "72772d70" // rw-p
        val p = c.parseRegions("0 0 7a00000000:4096:$ok:5b616e6f6e3a6120625d,1000:8:$ok:") // "[anon:a b]" y label vacío
        assertEquals(2, p.regions.size); assertFalse(p.truncated); assertEquals(0L, p.nextFrom)
        assertEquals(DaemonClient.Companion.Region(0x7a00000000L, 4096, "rw-p", "[anon:a b]"), p.regions[0])
        assertEquals("", p.regions[1].label)
        assertTrue(c.parseRegions("0 0 -").regions.isEmpty())
        val t = c.parseRegions("1 2000 1000:4096:$ok:"); assertTrue(t.truncated); assertEquals(0x2000L, t.nextFrom)
        for (bad in listOf("0 0", "2 0 -", "0 zz -", "0 0 1000:4096:$ok", "0 0 zz:4096:$ok:", "0 0 1000:-1:$ok:", "0 0 1000:4096:abc:", "0 0 1000:4096:$ok:zz"))
            assertTrue(bad, fails { c.parseRegions(bad) })
    }

    @Test fun read() {
        assertArrayEquals(byteArrayOf(1, 2, 3), c.parseRead("AQID", 3))
        assertTrue(fails { c.parseRead("AQID", 4) }); assertTrue(fails { c.parseRead("!!", 1) })
    }

    @Test fun find() {
        val r = c.parseFind("1 4096 7f00002000 7f00001000:0:aabb,7f00001010:2:ccdd")
        assertTrue(r.truncated); assertEquals(4096L, r.scanned); assertEquals(0x7f00002000L, r.scannedTo)
        assertEquals(2, r.hits.size); assertEquals(0x7f00001010L, r.hits[1].address); assertEquals(2, r.hits[1].patOff)
        assertArrayEquals(byteArrayOf(0xaa.toByte(), 0xbb.toByte()), r.hits[0].ctx)
        val e = c.parseFind("0 10 0 -"); assertFalse(e.truncated); assertTrue(e.hits.isEmpty())
        assertTrue(fails { c.parseFind("2 1 0 -") }); assertTrue(fails { c.parseFind("0 1 0") }); assertTrue(fails { c.parseFind("0 1 0 1:x:aa") })
    }
}
