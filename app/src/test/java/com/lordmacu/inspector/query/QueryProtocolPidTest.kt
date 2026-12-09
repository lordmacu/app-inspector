package com.lordmacu.inspector.query

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryProtocolPidTest {
    private fun p(l: String) = QueryProtocol.parse(l)

    @Test fun modulesPidAndProcs() {
        assertEquals(QueryRequest.Modules("com.x", 26141), p("modules com.x --pid 26141"))
        assertEquals(QueryRequest.Modules("com.x", null, true), p("modules com.x --procs"))
        assertEquals(QueryRequest.Modules("com.x"), p("modules com.x"))
        assertTrue(p("modules com.x --procs --pid 5") is QueryRequest.Invalid)
        assertNull(p("modules com.x --pid"))
    }

    @Test fun modulesRegions() {
        assertEquals(QueryRequest.Modules("com.x", 5, false, true, false, 0, 0), p("modules com.x --pid 5 --regions"))
        assertEquals(QueryRequest.Modules("com.x", 5, false, true, true, 0x7a00000000, 0x7b00000000), p("modules com.x --regions --all --pid 5 --from 0x7a00000000 --to 0x7b00000000"))
        assertTrue(p("modules com.x --regions") is QueryRequest.Invalid)
        assertTrue(p("modules com.x --regions --procs") is QueryRequest.Invalid)
        assertTrue(p("modules com.x --regions --procs --pid 5") is QueryRequest.Invalid)
        assertTrue(p("modules com.x --pid 5 --all") is QueryRequest.Invalid)
        assertTrue(p("modules com.x --pid 5 --from 0x10") is QueryRequest.Invalid)
        assertNull(p("modules com.x --pid 5 --regions --from 10"))
        assertNull(p("modules com.x --pid 5 --regions --to 0x0"))
        assertNull(p("modules com.x --pid 5 --regions --from 0x20 --to 0x10"))
        assertNull(p("modules com.x --pid 5 --regions --from"))
    }

    @Test fun pidRange() {
        assertEquals(QueryRequest.Modules("com.x", 1), p("modules com.x --pid 1"))
        assertEquals(QueryRequest.Modules("com.x", 4194304), p("modules com.x --pid 4194304"))
        for (bad in listOf("0", "4194305", "-1", "abc", "0x10", "1.5", "+5")) assertNull(bad, p("modules com.x --pid $bad"))
    }

    @Test fun nativeReadPid() {
        assertEquals(QueryRequest.NativeRead("com.x", "libc.so+0x10", 8, false, 77), p("native-read com.x libc.so+0x10 8 --pid 77"))
        assertEquals(QueryRequest.NativeRead("com.x", "0x7f001000", 8, true, 77), p("native-read com.x 0x7f001000 8 --b64 --pid 77"))
        assertEquals(QueryRequest.NativeRead("com.x", "0x7f001000", 8, true, 77), p("native-read com.x 0x7f001000 8 --pid 77 --b64"))
        assertNull(p("native-read com.x 0x7f001000 8 --pid 0"))
        assertNull(p("native-read com.x 0x7f001000 8 --pid"))
        assertNull(p("native-read com.x 0x7f001000 8 --pid 7 --pid 8"))
        assertNull(p("native-read com.x 0x7f001000 8 --procs"))
    }

    @Test fun nativeHwbp() {
        assertEquals(QueryRequest.NativeHwbp("com.x", 9, 0x7f12340000, "x", 1, 5000, 4), p("native-hwbp com.x 0x7f12340000 --pid 9"))
        assertEquals(QueryRequest.NativeHwbp("com.x", 9, 0x10, "rw", 64, 30000, 8), p("native-hwbp com.x 0x10 --len 8 --timeout 30000 --count 64 --type rw --pid 9"))
        assertTrue(p("native-hwbp com.x 0x10") is QueryRequest.Invalid)
        assertNull(p("native-hwbp com.x 0x10 --pid 0"))
        assertNull(p("native-hwbp com.x 10 --pid 9"))
        assertNull(p("native-hwbp com.x --pid 9"))
        for (bad in listOf("--type q", "--count 0", "--count 65", "--timeout 0", "--timeout 30001", "--len 3", "--len 0", "--count x", "--type"))
            assertNull(bad, p("native-hwbp com.x 0x10 --pid 9 $bad"))
    }

    @Test fun nativeHwbpV2AndPcap() {
        assertEquals(QueryRequest.NativeHwbp("com.x", 9, 0x10, "x", 1, 5000, 4, "x0:0:16,sp:-8:8", true, false), p("native-hwbp com.x 0x10 --pid 9 --deref x0:0:16,sp:-8:8 --ret"))
        assertEquals(QueryRequest.NativeHwbp("com.x", 9, 0x10, "x", 1, 600000, 4, null, false, true), p("native-hwbp-watch com.x 0x10 --pid 9 --timeout 600000"))
        assertNull(p("native-hwbp com.x 0x10 --pid 9 --timeout 600000"))
        for (bad in listOf("--deref x31:0:4", "--deref x0:0:0", "--deref x0:0:257", "--deref x0:0", "--deref foo:0:4", "--ret --ret"))
            assertNull(bad, p("native-hwbp com.x 0x10 --pid 9 $bad"))
        // chase (@off2:len2) + --stop (freeze-on-hit) en watch
        assertEquals(QueryRequest.NativeHwbp("com.x", 9, 0x10, "x", 1, 5000, 4, "x0:0x10:8@0:64", false, true, true, true),
            p("native-hwbp-watch com.x 0x10 --pid 9 --deref x0:0x10:8@0:64 --follow-threads --stop"))
        for (bad in listOf("--deref x0:0x10:8@0", "--deref x0:0x10:8@0:0", "--deref x0:0x10:8@0:257", "--deref x0:0x10:8@:8"))
            assertNull(bad, p("native-hwbp com.x 0x10 --pid 9 $bad"))
        // filtro + cadena
        assertEquals(QueryRequest.NativeHwbp("com.x", 9, 0x10, "x", 1, 5000, 4, null, false, true, false, false, "x2:eq:20", "x0:2e8:0:0:w:8:1"),
            p("native-hwbp-watch com.x 0x10 --pid 9 --filter x2:eq:20 --chain x0:2e8:0:0:w:8:1"))
        for (bad in listOf("--filter x2;eq", "--filter x2:eq:2 0", "--chain x0:2e8/w"))
            assertNull(bad, p("native-hwbp-watch com.x 0x10 --pid 9 $bad"))
        // native-hwbp-resume (SIGCONT)
        assertEquals(QueryRequest.NativeHwbpResume("com.x", 9), p("native-hwbp-resume com.x --pid 9"))
        assertTrue(p("native-hwbp-resume com.x") is QueryRequest.Invalid); assertNull(p("native-hwbp-resume com.x --pid 0"))
        assertEquals(QueryRequest.NativeHwbpPoll("com.x", "12:hwbp-3.ndjson"), p("native-hwbp-poll com.x --token 12:hwbp-3.ndjson"))
        assertEquals(QueryRequest.NativeHwbpPoll("com.x", "12:hwbp-3.ndjson", true), p("native-hwbp-stop com.x --token 12:hwbp-3.ndjson"))
        assertNull(p("native-hwbp-poll com.x --token ../a")); assertNull(p("native-hwbp-poll com.x"))
        assertEquals(QueryRequest.Pcap("com.x", "any", 443, null, 20, 2000), p("pcap com.x --port 443"))
        assertEquals(QueryRequest.Pcap("com.x", "wlan0", 80, "1.2.3.4", 5, 10), p("pcap com.x --port 80 --host 1.2.3.4 --iface wlan0 --seconds 5 --max 10"))
        assertTrue(p("pcap com.x") is QueryRequest.Invalid)
        for (bad in listOf("--port 0", "--port 443 --seconds 121", "--port 443 --max 4001", "--port 443 --host a.b", "--port 443 --iface a;b"))
            assertNull(bad, p("pcap com.x $bad"))
    }

    @Test fun nativeFindPid() {
        val r = p("native-find com.x aabb --module libc.so --pid 9") as QueryRequest.NativeFind
        assertEquals(9, r.pid); assertEquals("libc.so", r.module)
        assertNull((p("native-find com.x aabb") as QueryRequest.NativeFind).pid)
        assertNull(p("native-find com.x aabb --pid 4194305"))
    }
}
