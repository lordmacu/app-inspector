package com.lordmacu.inspector.daemon

import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

private class FakeProc(val uid: Int, var stat: String, val cmd: String? = null, val comm: String = "app", val ppid: Int = 1)

private class FakeFs : ProcFs {
    val procs = HashMap<Int, FakeProc>()
    var maps = ""
    val data = ByteArray(0x40000)
    val bad = ArrayList<LongRange>()      // lecturas que fallan
    var openCount = 0; var closeCount = 0
    var onOpen: (() -> Unit)? = null
    override fun uidOf(pid: Int) = procs[pid]?.uid
    override fun stat(pid: Int) = procs[pid]?.stat
    override fun listPids() = procs.keys.toList()
    override fun cmdline(pid: Int) = procs[pid]?.cmd
    override fun comm(pid: Int) = procs[pid]?.comm
    override fun readMaps(pid: Int) = if (pid in procs) maps else null
    override fun openMem(pid: Int): MemReader {
        openCount++; onOpen?.invoke()
        return object : MemReader {
            override fun read(addr: Long, dst: ByteArray, n: Int): Int {
                if (addr < 0 || addr + n > data.size || bad.any { addr <= it.last && addr + n - 1 >= it.first }) return 0
                System.arraycopy(data, addr.toInt(), dst, 0, n); return n
            }
            override fun close() { closeCount++ }
        }
    }
    fun put(addr: Int, s: String) { s.toByteArray(Charsets.ISO_8859_1).copyInto(data, addr) }
}

private fun mkStat(pid: Int, ppid: Int, start: Long, comm: String = "app") =
    "$pid ($comm) S $ppid " + List(17) { "0" }.joinToString(" ") + " $start 0"

class ProcMemTest {
    private val fs = FakeFs()
    private val maps = """
        00001000-00002000 r--p 00000000 fd:00 1 /lib/libA.so
        00002000-00003000 r-xp 00001000 fd:00 1 /lib/libA.so
        00003000-00004000 rw-p 00000000 00:00 0 [anon:.bss]
        00010000-00011000 r--p 00000000 fd:00 2 /data/app/base.apk
        00020000-00021000 ---p 00000000 00:00 0
        00030000-00032000 r--p 00000000 00:00 0
        00033000-00034000 r--p 00000000 fd:00 3 /lib/libB.so (deleted)
    """.trimIndent()
    private fun p(c: ProcMem = ProcMem(fs)) = c

    init {
        fs.procs[100] = FakeProc(10213, mkStat(100, 1, 777), "com.x.app\u0000arg")
        fs.procs[101] = FakeProc(10213, mkStat(101, 100, 888), "", "child")
        fs.procs[200] = FakeProc(999, mkStat(200, 1, 5))
        fs.maps = maps
        fs.put(0x1000, "\u007fELF"); fs.put(0x33000, "\u007fELF"); fs.put(0x10000, "PK\u0003\u0004")
    }

    @Test fun statParsesAfterLastParen() {
        assertEquals(7 to 12345L, ProcMem.statFields(mkStat(1, 7, 12345, "we ird) (x")))
        assertNull(ProcMem.statFields("garbage"))
    }

    @Test fun statusUidParsing() {
        assertEquals(10213, ProcMem.statusUid("Name:\tx\nUid:\t10213\t10213\t10213\t10213\nGid:\t1\t1\t1\t1\n"))
        assertNull(ProcMem.statusUid("Uid:\t10213\t0\t10213\t10213\n"))  // real != effective
        assertNull(ProcMem.statusUid("Name:\tx\n"))
        assertNull(ProcMem.statusUid("Uid:\tabc\t1\n")); assertNull(ProcMem.statusUid("Uid:\t5\n"))
    }

    @Test fun appUidFloor() {
        assertTrue(ProcMem.isAppUid(10510)); assertTrue(ProcMem.isAppUid(1010510))
        assertTrue(!ProcMem.isAppUid(1000)); assertTrue(!ProcMem.isAppUid(0)); assertTrue(!ProcMem.isAppUid(20000))
    }

    @Test fun pidAndAddressParsing() {
        assertEquals(null, ProcMem.parsePid("0")); assertEquals(null, ProcMem.parsePid("4194305")); assertEquals(null, ProcMem.parsePid("x1"))
        assertEquals(4194304, ProcMem.parsePid("4194304"))
        assertEquals(0x1234L, ProcMem.parseAddr("b400000000001234"))  // etiqueta quitada
        assertEquals(null, ProcMem.parseAddr("0x12")); assertEquals(null, ProcMem.parseAddr(""))
    }

    @Test fun pprocsListsOnlyAppUid() {
        assertEquals("ok 100:1:${DataDirReader.stringToHex("com.x.app")},101:100:${DataDirReader.stringToHex("child")}", p().pprocs(10213))
        assertEquals("ok -", p().pprocs(4242))
    }

    @Test fun errors() {
        val c = p()
        assertEquals("err no-pid", c.pmaps(999, 10213))
        assertEquals("err pid-not-app", c.pmaps(200, 10213))
        fs.onOpen = { fs.procs[100]!!.stat = mkStat(100, 1, 778) }
        assertEquals("err pid-changed", c.pmaps(100, 10213))
        assertEquals(fs.openCount, fs.closeCount)  // el fd se cierra también al fallar
        fs.onOpen = null; fs.procs[100]!!.stat = mkStat(100, 1, 777)
        assertTrue(c.pmaps(100, 10213).startsWith("ok "))
        assertEquals(fs.openCount, fs.closeCount)
    }

    @Test fun modulesOnlyElfWithBssAndDeleted() {
        val b = ProcMem.hex(0x1000); val n = DataDirReader.stringToHex("/lib/libA.so")
        assertEquals("ok $b:12288:$n,${ProcMem.hex(0x33000)}:4096:${DataDirReader.stringToHex("/lib/libB.so")}", p().pmaps(100, 10213))
    }

    @Test fun preadRanges() {
        val c = p()
        fs.put(0x1010, "hello")
        assertEquals("ok " + Base64.getEncoder().encodeToString("hello".toByteArray()), c.pread(100, 10213, 0x1010, 5))
        assertEquals("err unreadable", c.pread(100, 10213, 0x1ffe, 4))   // cruza dos regiones
        assertEquals("err unreadable", c.pread(100, 10213, 0x20010, 4))  // sin 'r'
        assertEquals("err unreadable", c.pread(100, 10213, 0x50000, 4))  // sin región
        assertEquals("err unreadable", c.pread(100, 10213, Long.MAX_VALUE - 1, 65536))  // overflow
        fs.bad += 0x1010L..0x1010L
        assertEquals("err unreadable", c.pread(100, 10213, 0x1010, 5))   // lectura corta
        assertEquals("err bad-args", c.pread(100, 10213, 0x1010, 65537))
    }

    @Test fun pdumpBestEffortStopsAtUnreadable() {
        val c = ProcMem(fs, chunk = 0x1000)
        fs.put(0x1010, "hello")
        val full = java.io.ByteArrayOutputStream()
        assertEquals("ok 5", c.pdump(100, 10213, 0x1010, 5, full))
        assertEquals("hello", String(full.toByteArray(), Charsets.ISO_8859_1))
        // 0x1000 legible, 0x2000 ilegible: el volcado corta ahí (parcial), no falla
        fs.bad += 0x2000L..0x2fffL
        val part = java.io.ByteArrayOutputStream()
        assertEquals("ok 4096", c.pdump(100, 10213, 0x1000, 0x3000, part))
        assertEquals(0x1000, part.size())
        assertEquals("err bad-args", c.pdump(100, 10213, 0x1000, 0, java.io.ByteArrayOutputStream()))
        assertEquals("err bad-args", c.pdump(100, 10213, 0x1000, (512L shl 20) + 1, java.io.ByteArrayOutputStream()))
        assertEquals("err no-pid", c.pdump(999, 10213, 0x1000, 8, java.io.ByteArrayOutputStream()))
    }

    private fun find(pat: String, max: Int = 100, from: Long = 0, to: Long = 0, after: Long = 0, mod: String? = null, c: ProcMem = p()) =
        c.pfind(100, 10213, pat.toByteArray(Charsets.ISO_8859_1), max, from, to, after, mod)

    @Test fun findSplitAcrossChunksAndContext() {
        val c = ProcMem(fs, chunk = 16)
        fs.put(0x100e, "NEEDLE")  // cruza el borde del primer trozo
        val r = find("NEEDLE", c = c).split(' ')
        assertEquals("0", r[1])
        assertEquals("${ProcMem.hex(0x100e)}:14:" + DataDirReader.encode(fs.data.copyOfRange(0x1000, 0x1024), "hex"), r[4])
    }

    @Test fun findTruncatesOnMaxHitsWithResume() {
        fs.put(0x1100, "AB"); fs.put(0x1200, "AB"); fs.put(0x1300, "AB")
        val r = find("AB", max = 2).split(' ')
        assertEquals("1", r[1]); assertEquals(ProcMem.hex(0x1300), r[3])
        assertEquals(2, r[4].split(',').size)
        assertTrue(r[4].startsWith("${ProcMem.hex(0x1100)}:16:"))
        assertEquals("ok 0", find("AB", after = 0x1300).substring(0, 4))  // `after` solo mueve el inicio
    }

    @Test fun findByteAndTimeCapsAreInjectable() {
        val byBytes = ProcMem(fs, maxBytes = 1, chunk = 0x1000).pfind(100, 10213, "zz".toByteArray(), 100, 0, 0, 0, null)
        assertEquals("ok 1 4096 ${ProcMem.hex(0x2000)} -", byBytes)
        var t = 0L
        val byTime = ProcMem(fs, maxMs = 10, chunk = 0x1000, nowMs = { t += 100; t }).pfind(100, 10213, "zz".toByteArray(), 100, 0, 0, 0, null)
        assertTrue(byTime.startsWith("ok 1 "))
    }

    @Test fun failingChunkSkipsOnlyItsRegion() {
        fs.put(0x30100, "QQ"); fs.put(0x33100, "QQ")
        fs.bad += 0x30000L..0x30fffL
        val r = find("QQ").split(' ')
        assertEquals("0", r[1]); assertTrue(r[4].startsWith(ProcMem.hex(0x33100)))
    }

    @Test fun findModuleFilterAndFromTo() {
        fs.put(0x1100, "ZZ"); fs.put(0x33100, "ZZ"); fs.put(0x30100, "ZZ")
        assertTrue(find("ZZ", mod = "libB.so").split(' ')[4].startsWith(ProcMem.hex(0x33100)))
        assertEquals("err no-module libC.so", find("ZZ", mod = "libC.so"))
        val r = find("ZZ", from = 0x30000, to = 0x31000).split(' ')
        assertEquals(ProcMem.hex(0x31000), r[3])
        assertEquals("${ProcMem.hex(0x30100)}:16:" + DataDirReader.encode(fs.data.copyOfRange(0x300f0, 0x30112), "hex"), r[4])
        assertEquals("err bad-pattern", p().pfind(100, 10213, ByteArray(0), 1, 0, 0, 0, null))
    }

    @Test fun taggedFromIsAcceptedAndReportedUntagged() {
        fs.put(0x1100, "TT")
        // el daemon quita la etiqueta antes de llamar; los hits salen sin ella
        val from = ProcMem.parseAddr("b400000000001000")!!
        assertTrue(find("TT", from = from).split(' ')[4].startsWith(ProcMem.hex(0x1100)))
    }

    private fun hx(s: String) = DataDirReader.stringToHex(s)

    @Test fun regionsListsAllWithHexLabelsAndFilters() {
        fs.maps += "\n00040000-00041000 rw-p 00000000 00:00 0 [anon:scudo:primary]\n00050000-00051000 rw-p 00000000 00:00 0 [anon:my heap x]"
        val all = p().pregions(100, 10213, 0, 0, false)
        assertTrue(all, all.startsWith("ok 0 0 1000:4096:${hx("r--p")}:${hx("/lib/libA.so")},"))
        assertTrue(all.contains("50000:4096:${hx("rw-p")}:${hx("[anon:my heap x]")}"))  // label con espacios
        assertTrue(all.contains("20000:4096:${hx("---p")}:,"))  // label vacío sobrevive
        val w = p().pregions(100, 10213, 0, 0, true)
        assertEquals("ok 0 0 3000:4096:${hx("rw-p")}:${hx("[anon:.bss]")},40000:4096:${hx("rw-p")}:${hx("[anon:scudo:primary]")},50000:4096:${hx("rw-p")}:${hx("[anon:my heap x]")}", w)
        // from/to: lo>=from y lo<to
        assertEquals("ok 0 0 40000:4096:${hx("rw-p")}:${hx("[anon:scudo:primary]")}", p().pregions(100, 10213, 0x40000, 0x50000, true))
        assertEquals("ok 0 0 -", p().pregions(100, 10213, 0x60000, 0, false))
    }

    @Test fun regionsCapAt200WithNextFrom() {
        fs.maps = (0 until 250).joinToString("\n") { "%08x-%08x rw-p 00000000 00:00 0 [anon:r$it]".format(0x1000 * (it + 1), 0x1000 * (it + 1) + 0x800) }
        val r1 = p().pregions(100, 10213, 0, 0, true).split(' ')
        assertEquals("1", r1[1]); assertEquals(200, r1[3].split(',').size)
        assertEquals(ProcMem.hex(0x1000L * 200 + 0x800), r1[2])  // hi de la última devuelta
        val r2 = p().pregions(100, 10213, ProcMem.parseAddr(r1[2])!!, 0, true).split(' ')
        assertEquals("0", r2[1]); assertEquals("0", r2[2]); assertEquals(50, r2[3].split(',').size)
        // exactamente 200 no trunca
        fs.maps = fs.maps.lines().take(200).joinToString("\n")
        assertTrue(p().pregions(100, 10213, 0, 0, true).startsWith("ok 0 0 "))
    }

    @Test fun regionsValidatesLikeOthers() {
        assertEquals("err no-pid", p().pregions(5, 10213, 0, 0, true))
        assertEquals("err pid-not-app", p().pregions(200, 10213, 0, 0, true))
    }
}

class ProcMemHandleTest {
    private val root = Files.createTempDirectory("pm").toFile().also { File(it, "com.x.a").mkdirs() }
    private val fs = FakeFs().apply {
        procs[100] = FakeProc(10213, mkStat(100, 1, 7), "com.x.a")
        maps = "00001000-00002000 r--p 00000000 fd:00 1 /lib/libA.so"
        put(0x1000, "\u007fELF")
    }
    private fun d(allow: Set<String> = setOf("com.x.a")) = InspectorDaemon(DaemonLogicTest.FakeShell(), WrapRegistry(File.createTempFile("wrap", ".txt").also { it.delete() }),
        { allow }, 10213, dataRoot = root.path, procMem = ProcMem(fs), appUid = { 10213 })

    @Test fun systemUidIsRefusedInAll4() {
        for (u in listOf(0, 1000)) {
            val d = InspectorDaemon(DaemonLogicTest.FakeShell(), WrapRegistry(File.createTempFile("wrap", ".txt").also { it.delete() }),
                { setOf("com.x.a") }, 10213, dataRoot = root.path, procMem = ProcMem(fs), appUid = { u })
            for (c in listOf("pprocs com.x.a", "pmaps com.x.a 100", "pread com.x.a 100 1000 4", "pfind com.x.a 100 7f 0 0 0 0"))
                assertEquals("err not-app-uid", d.handle(c, 10213))
        }
    }

    @Test fun phwbpWiringAndValidation() {
        val canon = "{\"opened\":2,\"of\":2,\"errno\":0}\n{\"tid\":100,\"pc\":\"0x1000\",\"sp\":\"0x2000\",\"x\":[]}\n{\"done\":true,\"hits\":1,\"timedout\":false,\"alive\":true}\n"
        var args: List<Any>? = null
        val d = InspectorDaemon(DaemonLogicTest.FakeShell(), WrapRegistry(File.createTempFile("wrap", ".txt").also { it.delete() }),
            { setOf("com.x.a") }, 10213, dataRoot = root.path, procMem = ProcMem(fs), appUid = { 10213 },
            hwbpExec = { pid, addr, type, count, tmo, len, dh, ret, stk -> args = listOf(pid, addr, type, count, tmo, len, dh, ret, stk); canon })
        val r = d.handle("phwbp com.x.a 100 7f12340000 rw 3 4000 8 783a303a34 1 6", 10213)  // 6 = stackDepth (argv[14])
        assertEquals("ok " + Base64.getEncoder().encodeToString(canon.toByteArray()), r)
        assertEquals(canon, String(Base64.getDecoder().decode(r.removePrefix("ok "))))
        assertEquals(listOf(100, 0x7f12340000L, "rw", 3, 4000, 8, "783a303a34", true, 6), args)
        args = null
        for (bad in listOf("100 1000 q 1 100 4", "100 1000 x 0 100 4", "100 1000 x 65 100 4", "100 1000 x 1 0 4", "100 1000 x 1 30001 4",
            "100 1000 x 1 100 3", "100 1000 x 1 100 16", "0 1000 x 1 100 4", "100 zz x 1 100 4", "100 1000 x a 100 4"))
            assertEquals(bad, "err bad-args", d.handle("phwbp com.x.a $bad - 0", 10213))
        for (bad in listOf("100 1000 x 1 100 4 zz 0", "100 1000 x 1 100 4 - 2"))
            assertEquals(bad, "err bad-args", d.handle("phwbp com.x.a $bad", 10213))
        assertEquals("err no-pid", d.handle("phwbp com.x.a 5 1000 x 1 100 4 - 0", 10213))
        assertEquals("err not-enabled", InspectorDaemon(DaemonLogicTest.FakeShell(), WrapRegistry(File.createTempFile("wrap", ".txt").also { it.delete() }),
            { emptySet() }, 10213, dataRoot = root.path, procMem = ProcMem(fs), appUid = { 10213 }).handle("phwbp com.x.a 100 1000 x 1 100 4 - 0", 10213))
        assertEquals(null, args)
    }

    @Test fun phwbpWatchPollStopPcap() {
        val tok = "4242:hwbp-17.ndjson"
        var watch: List<Any>? = null; var stopped: String? = null; var pc: List<Any>? = null; var resumed: Int? = null; var pd: List<Any>? = null
        var file = "{\"opened\":1,\"of\":1,\"errno\":0}\n"
        val d = InspectorDaemon(DaemonLogicTest.FakeShell(), WrapRegistry(File.createTempFile("wrap", ".txt").also { it.delete() }),
            { setOf("com.x.a") }, 10213, dataRoot = root.path, procMem = ProcMem(fs), appUid = { 10213 },
            hwbpWatchExec = { pid, addr, type, count, tmo, len, dh, ret, follow, stop, fh, ch, stk -> watch = listOf(pid, addr, type, count, tmo, len, dh, ret, follow, stop, fh, ch, stk); tok },
            hwbpPollExec = { file }, hwbpStopExec = { stopped = it }, hwbpResumeExec = { resumed = it },
            pcapExec = { i, port, h, s, m -> pc = listOf(i, port, h, s, m); "/data/local/tmp/cap-1.pcap 12" },
            pdumpExec = { pid, uid, addr, len -> pd = listOf(pid, uid, addr, len); "/data/local/tmp/inspectord/dump-1.bin 4096" })
        assertEquals("ok $tok", d.handle("phwbp-watch com.x.a 100 1000 x 2 600000 4 - 0 1 1", 10213))  // size 12: sin stack (back-compat)
        assertEquals(listOf(100, 0x1000L, "x", 2, 600000, 4, "-", false, true, true, "-", "-", 0), watch)
        assertEquals("ok $tok", d.handle("phwbp-watch com.x.a 100 1000 x 2 600000 4 - 0 1 1 6", 10213))  // size 13: stackDepth 6, sin filter/chain
        assertEquals(listOf(100, 0x1000L, "x", 2, 600000, 4, "-", false, true, true, "-", "-", 6), watch)
        assertEquals("ok $tok", d.handle("phwbp-watch com.x.a 100 1000 x 2 600000 4 - 0 1 1 78323a65713a3230 78303a3265383a303a303a773a383a31", 10213))  // size 14: filter+chain, sin stack
        assertEquals(listOf(100, 0x1000L, "x", 2, 600000, 4, "-", false, true, true, "78323a65713a3230", "78303a3265383a303a303a773a383a31", 0), watch)
        assertEquals("ok $tok", d.handle("phwbp-watch com.x.a 100 1000 x 2 600000 4 - 0 1 1 78323a65713a3230 78303a3265383a303a303a773a383a31 9", 10213))  // size 15: filter+chain+stackDepth 9
        assertEquals(listOf(100, 0x1000L, "x", 2, 600000, 4, "-", false, true, true, "78323a65713a3230", "78303a3265383a303a303a773a383a31", 9), watch)
        assertEquals("err bad-args", d.handle("phwbp-watch com.x.a 100 1000 x 2 600000 4 - 0 1 1 zz -", 10213))
        assertEquals("err bad-args", d.handle("phwbp-watch com.x.a 100 1000 x 2 600001 4 - 0 1 1", 10213))
        assertEquals("ok", d.handle("phwbp-resume com.x.a 100", 10213)); assertEquals(100, resumed)
        assertEquals("err bad-args", d.handle("phwbp-resume com.x.a 0", 10213))
        assertEquals("ok 0 " + Base64.getEncoder().encodeToString(file.toByteArray()), d.handle("phwbp-poll com.x.a $tok", 10213))
        file += "{\"done\":true,\"hits\":0,\"timedout\":true,\"alive\":true}\n"
        assertEquals("ok 1 " + Base64.getEncoder().encodeToString(file.toByteArray()), d.handle("phwbp-poll com.x.a $tok", 10213))
        assertEquals("err bad-args", d.handle("phwbp-poll com.x.a ../x:hwbp-1.ndjson", 10213))
        assertEquals("err bad-args", d.handle("phwbp-stop com.x.a 1:hwbp-1.txt", 10213))
        assertEquals("err unknown-token", d.handle("phwbp-poll com.x.a 9:hwbp-9.ndjson", 10213))  // token que este daemon no arrancó
        assertEquals("err unknown-token", d.handle("phwbp-stop com.x.a 9:hwbp-9.ndjson", 10213))
        assertEquals("ok", d.handle("phwbp-stop com.x.a $tok", 10213)); assertEquals(tok, stopped)
        assertEquals("ok /data/local/tmp/cap-1.pcap 12", d.handle("pcap com.x.a any 443 31302e302e302e31 20 2000", 10213))
        assertEquals(listOf("any", 443, "31302e302e302e31", 20, 2000), pc)
        for (bad in listOf("any 0 - 20 2000", "any 443 - 0 2000", "any 443 - 121 2000", "any 443 - 20 4001", "any 443 zz 20 2000", "a;b 443 - 20 2000"))
            assertEquals(bad, "err bad-args", d.handle("pcap com.x.a $bad", 10213))
        // pdump <pkg> <pid> <addrHex> <lenHex> -> ok <ruta> <bytes>
        assertEquals("ok /data/local/tmp/inspectord/dump-1.bin 4096", d.handle("pdump com.x.a 100 1000 2000", 10213))
        assertEquals(listOf("100", "10213", "4096", "8192"), pd!!.map { it.toString() })  // pid,uid Int; addr,len Long (0x1000, 0x2000)
        assertEquals("err bad-args", d.handle("pdump com.x.a 100 1000 0", 10213))       // len 0
        assertEquals("err bad-args", d.handle("pdump com.x.a 100 zz 10", 10213))        // addr inválido
        assertEquals("err no-pid", d.handle("pdump com.x.a 5 1000 10", 10213))
    }

    @Test fun handleWiring() {
        val d = d()
        assertEquals("ok 100:1:${DataDirReader.stringToHex("com.x.a")}", d.handle("pprocs com.x.a", 10213))
        assertTrue(d.handle("pmaps com.x.a 100", 10213).startsWith("ok 1000:4096:"))
        assertEquals("ok " + Base64.getEncoder().encodeToString("\u007fELF".toByteArray(Charsets.ISO_8859_1)), d.handle("pread com.x.a 100 b400000000001000 4", 10213))
        assertEquals("ok 0 4096 2000 1000:0:7f454c46" + DataDirReader.encode(fs.data.copyOfRange(0x1004, 0x1014), "hex"), d.handle("pfind com.x.a 100 7f454c46 0 0 0 0", 10213))
        assertTrue(d.handle("pregions com.x.a 100 0 0 0", 10213).startsWith("ok 0 0 1000:4096:"))
        assertEquals("err bad-args", d.handle("pregions com.x.a 100 0 0 2", 10213))
        assertEquals("err bad-args", d.handle("pregions com.x.a 100 zz 0 1", 10213))
        assertEquals("err bad-args", d.handle("pmaps com.x.a abc", 10213))
        assertEquals("err bad-args", d.handle("pread com.x.a 0 1000 4", 10213))
        assertEquals("err bad-pattern", d.handle("pfind com.x.a 100 7f4 0 0 0 0", 10213))
        assertEquals("err no-pid", d.handle("pmaps com.x.a 5", 10213))
        assertEquals("err not-enabled", d(emptySet()).handle("pmaps com.x.a 100", 10213))
        assertEquals("err denied", d.handle("pmaps com.x.a 100", 1))
    }
}
