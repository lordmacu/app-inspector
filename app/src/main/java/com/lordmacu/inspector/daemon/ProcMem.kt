package com.lordmacu.inspector.daemon

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Lector posicional de /proc/<pid>/mem: devuelve los bytes leídos (< n = corto o error). */
interface MemReader : Closeable { fun read(addr: Long, dst: ByteArray, n: Int): Int }

/** Acceso a /proc detrás de una interfaz (los tests inyectan un falso). */
interface ProcFs {
    fun uidOf(pid: Int): Int?        // null = el pid no existe
    fun stat(pid: Int): String?      // contenido de /proc/<pid>/stat
    fun listPids(): List<Int>
    fun cmdline(pid: Int): String?   // crudo, con NUL entre argumentos
    fun comm(pid: Int): String?
    fun readMaps(pid: Int): String?  // acotado a 8 MiB
    fun openMem(pid: Int): MemReader // IOException si no se puede abrir
}

object RealProcFs : ProcFs {
    // /proc/<pid>/status y no el dueño del inodo: en un proceso no-dumpable el inodo pasa a root
    override fun uidOf(pid: Int): Int? = runCatching { ProcMem.statusUid(File("/proc/$pid/status").readText()) }.getOrNull()
    override fun stat(pid: Int) = runCatching { File("/proc/$pid/stat").readText() }.getOrNull()
    override fun listPids() = File("/proc").list()?.mapNotNull { it.toIntOrNull() } ?: emptyList()
    override fun cmdline(pid: Int) = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull()
    override fun comm(pid: Int) = runCatching { File("/proc/$pid/comm").readText().trim() }.getOrNull()
    override fun readMaps(pid: Int): String? = try {
        File("/proc/$pid/maps").inputStream().use { i ->
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
            while (out.size() < ProcMem.MAX_MAPS) { val n = i.read(b); if (n < 0) break; out.write(b, 0, n) }
            out.toString("UTF-8")
        }
    } catch (_: IOException) { null }
    override fun openMem(pid: Int): MemReader {
        val ch = RandomAccessFile("/proc/$pid/mem", "r").channel  // el fd queda atado al mm de ese proceso
        return object : MemReader {
            override fun read(addr: Long, dst: ByteArray, n: Int): Int {
                val bb = java.nio.ByteBuffer.wrap(dst, 0, n); var got = 0
                try { while (got < n) { val k = ch.read(bb, addr + got); if (k <= 0) break; got += k } } catch (_: IOException) { }
                return got
            }
            override fun close() = ch.close()
        }
    }
}

class MapRegion(val lo: Long, val hi: Long, val perms: String, val offset: Long, val path: String)
class ProcModule(val base: Long, val hi: Long, val path: String)

/** pprocs/pmaps/pread/pfind: memoria de otro proceso de la app vía /proc. Todas devuelven `ok …` o `err …`. */
class ProcMem(
    private val fs: ProcFs,
    private val maxBytes: Long = MAX_DUMP,
    private val maxMs: Long = 15_000,
    private val chunk: Int = 1 shl 20,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private fun fail(code: String): Nothing = throw IllegalArgumentException(code)
    private fun guard(f: () -> String): String = try { f() } catch (e: IllegalArgumentException) { "err ${e.message}" }

    fun pprocs(uid: Int): String = guard {
        val rows = fs.listPids().sorted().mapNotNull { pid ->
            if (fs.uidOf(pid) != uid) return@mapNotNull null
            val ppid = statFields(fs.stat(pid) ?: return@mapNotNull null)?.first ?: return@mapNotNull null
            val name = fs.cmdline(pid)?.substringBefore('\u0000')?.takeIf { it.isNotEmpty() } ?: fs.comm(pid) ?: ""
            "$pid:$ppid:${DataDirReader.stringToHex(name)}"
        }.take(MAX_PROCS)
        "ok " + rows.ifEmpty { listOf("-") }.joinToString(",")
    }

    fun pmaps(pid: Int, uid: Int): String = guard {
        session(pid, uid) { regions, mem ->
            "ok " + modules(regions, mem).map { "${hex(it.base)}:${it.hi - it.base}:${DataDirReader.stringToHex(it.path)}" }
                .ifEmpty { listOf("-") }.joinToString(",")
        }
    }

    /** Regiones de maps (no solo ELF) con lo>=from y lo<to (to=0 sin tope); [onlyW] = solo con 'w'. Tope [MAX_REGIONS]. */
    fun pregions(pid: Int, uid: Int, from: Long, to: Long, onlyW: Boolean): String = guard {
        session(pid, uid) { regions, _ ->
            val sel = regions.filter { it.hi > it.lo && it.lo >= from && (to == 0L || it.lo < to) && (!onlyW || it.perms.getOrNull(1) == 'w') }
                .sortedBy { it.lo }
            val page = sel.take(MAX_REGIONS)
            val trunc = sel.size > MAX_REGIONS
            val rows = page.map { "${hex(it.lo)}:${it.hi - it.lo}:${DataDirReader.stringToHex(it.perms)}:${DataDirReader.stringToHex(it.path)}" }
            "ok ${if (trunc) 1 else 0} ${hex(if (trunc) page.last().hi else 0L)} ${rows.ifEmpty { listOf("-") }.joinToString(",")}"
        }
    }

    /** null si [pid] existe y es del uid de la app; si no, el `err …` (phwbp lo comprueba antes de lanzar el helper). */
    fun ownerError(pid: Int, uid: Int): String? = when (fs.uidOf(pid)) { null -> "err no-pid"; uid -> null; else -> "err pid-not-app" }

    fun pread(pid: Int, uid: Int, addr: Long, len: Int): String = guard {
        if (len !in 1..MAX_READ) fail("bad-args")
        session(pid, uid) { regions, mem ->
            if (!rangeReadable(regions, addr, len.toLong())) fail("unreadable")
            val b = ByteArray(len)
            if (mem.read(addr, b, len) != len) fail("unreadable")
            "ok " + DataDirReader.encode(b, "base64")
        }
    }

    /** Vuelca [len] bytes desde [addr] del proceso a [out] (best-effort: para en el 1er trozo ilegible = volcado parcial). Devuelve "ok <bytesEscritos>". */
    fun pdump(pid: Int, uid: Int, addr: Long, len: Long, out: java.io.OutputStream): String = guard {
        if (len < 1 || len > maxBytes) fail("bad-args")
        session(pid, uid) { _, mem ->
            var at = addr; var remaining = len; var written = 0L
            val buf = ByteArray(chunk)
            while (remaining > 0) {
                val n = minOf(chunk.toLong(), remaining).toInt()
                val got = mem.read(at, buf, n)
                if (got <= 0) break                      // región no mapeada/ilegible: corta aquí
                out.write(buf, 0, got); written += got; at += got; remaining -= got
                if (got < n) break
            }
            "ok $written"
        }
    }

    /** Espejo de nativeFindInto del agente. [module]: nombre (basename) o sufijo de ruta. */
    fun pfind(pid: Int, uid: Int, pat: ByteArray, max: Int, from: Long, to: Long, after: Long, module: String?): String = guard {
        if (pat.isEmpty() || pat.size > 256) fail("bad-pattern")
        val maxHits = (if (max == 0) 100 else max).coerceIn(1, 200)
        session(pid, uid) { all, mem ->
            var regions = all.filter { it.perms.startsWith("r") && it.hi > it.lo && !it.path.startsWith("[vvar") }.map { it.lo to it.hi }
            if (module != null) {
                val mine = modules(all, mem).filter { moduleMatches(it.path, module) }
                if (mine.isEmpty()) fail("no-module $module")
                regions = regions.filter { r -> mine.any { r.first >= it.base && r.first < it.hi } }
            }
            val full = clipRegions(regions, from, to, 0)
            regions = clipRegions(regions, from, to, after)
            val hits = ArrayList<String>()
            var scanned = 0L; val t0 = nowMs()
            var resume = if (to != 0L) to else if (regions.isEmpty()) maxOf(from, after) else regions.last().second
            var trunc = false
            val step = maxOf(chunk, pat.size + 1)  // sin esto un trozo ≤ pat-1 no avanzaría
            val buf = ByteArray(step)
            scan@ for (r in regions) {
                var at = r.first
                while (at < r.second) {
                    if (scanned >= maxBytes || nowMs() - t0 > maxMs) { trunc = true; resume = at; break@scan }
                    val n = minOf(step.toLong(), r.second - at).toInt()
                    if (mem.read(at, buf, n) != n) break  // el trozo falla: se abandona solo esta región
                    scanned += n
                    for (off in findAll(buf, n, pat)) {
                        val a = at + off
                        if (hits.size >= maxHits) { trunc = true; resume = a; break@scan }
                        val rlo = full.firstOrNull { a >= it.first && a < it.second }?.first ?: r.first
                        val back = minOf(16L, 255L - minOf(pat.size, 255))
                        val lo = maxOf(rlo, if (a >= back) a - back else 0L)
                        val hi = minOf(r.second, a + pat.size + 16, lo + 255)
                        val ctx = ByteArray((hi - lo).toInt())
                        val ok = mem.read(lo, ctx, ctx.size) == ctx.size
                        hits += "${hex(a)}:${if (ok) a - lo else 0}:${if (ok) DataDirReader.encode(ctx, "hex") else ""}"
                    }
                    if (n.toLong() == r.second - at) break
                    at += n - (pat.size - 1)  // solapa pat-1 bytes: un patrón partido entre trozos se encuentra
                }
            }
            "ok ${if (trunc) 1 else 0} $scanned ${hex(resume)} ${hits.ifEmpty { listOf("-") }.joinToString(",")}"
        }
    }

    /** Prueba de pertenencia anti-TOCTOU (spec): starttime y uid iguales antes y después de abrir mem. El fd se cierra siempre. */
    private fun <T> session(pid: Int, uid: Int, f: (List<MapRegion>, MemReader) -> T): T {
        val t1 = statFields(fs.stat(pid) ?: fail("no-pid"))?.second ?: fail("no-pid")
        val u1 = fs.uidOf(pid) ?: fail("no-pid")
        if (u1 != uid) fail("pid-not-app")
        val mem = try { fs.openMem(pid) } catch (_: IOException) { fail(if (fs.stat(pid) == null) "no-pid" else "unreadable") }
        return mem.use {
            val maps = fs.readMaps(pid) ?: fail(if (fs.stat(pid) == null) "no-pid" else "unreadable")
            val t2 = fs.stat(pid)?.let { statFields(it)?.second }
            if (t2 != t1 || fs.uidOf(pid) != uid) fail("pid-changed")
            f(parseMaps(maps), mem)
        }
    }

    /** Módulos ELF desde maps (ver spec): archivo con offset 0 abre; misma ruta o .bss/anónimo contiguo extiende. */
    fun modules(regions: List<MapRegion>, mem: MemReader): List<ProcModule> {
        val out = ArrayList<ProcModule>()
        var cur: ProcModule? = null
        val hdr = ByteArray(4)
        fun flush() { cur?.let { if (mem.read(it.base, hdr, 4) == 4 && hdr.contentEquals(ELF)) out += it } }
        var hi = 0L; var path = ""; var base = 0L
        for (r in regions) {
            val file = r.path.startsWith("/")
            val c = cur
            when {
                c != null && ((file && r.path == path) || (!file && (r.path.isEmpty() || r.path == "[anon:.bss]") && r.lo == hi)) -> { hi = r.hi; cur = ProcModule(base, hi, path) }
                file && r.offset == 0L -> { flush(); path = r.path; base = r.lo; hi = r.hi; cur = ProcModule(base, hi, path) }
                file -> { flush(); cur = null }
            }
        }
        flush()
        return out
    }

    companion object {
        const val MAX_MAPS = 8 shl 20
        const val MAX_PROCS = 512
        const val MAX_REGIONS = 200
        const val MAX_READ = 65536
        const val MAX_DUMP = 512L shl 20
        const val MAX_PID = 4194304
        private val ELF = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
        private const val UNTAG = 0x00FFFFFFFFFFFFFFL

        /** Uid de la app: 10000..19999 por usuario (rechaza root, system y shell). */
        fun isAppUid(uid: Int) = uid % 100000 in 10000..19999

        /** Uid de la línea `Uid:` (real effective saved fs) de /proc/<pid>/status; null si real != effective o está mal formada. */
        fun statusUid(text: String): Int? {
            val f = text.lineSequence().firstOrNull { it.startsWith("Uid:") }?.removePrefix("Uid:")?.trim()?.split(Regex("\\s+")) ?: return null
            val real = f.getOrNull(0)?.toIntOrNull() ?: return null
            val eff = f.getOrNull(1)?.toIntOrNull() ?: return null
            return real.takeIf { it == eff }
        }

        fun hex(v: Long) = java.lang.Long.toHexString(v)

        fun parsePid(s: String): Int? = s.toIntOrNull()?.takeIf { it in 1..MAX_PID }

        /** Hex sin 0x (1..16 dígitos) y sin la etiqueta TBI/MTE del byte alto; null si no es hex. */
        fun parseAddr(s: String): Long? =
            if (s.isEmpty() || s.length > 16 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) null
            else java.lang.Long.parseUnsignedLong(s, 16) and UNTAG

        fun parseHexBytes(s: String): ByteArray? =
            if (s.isEmpty() || s.length % 2 != 0 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) null
            else ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        /** (ppid, starttime) de /proc/<pid>/stat: se parsea tras el ÚLTIMO ')' (el comm puede traer paréntesis y espacios). */
        fun statFields(stat: String): Pair<Int, Long>? {
            val i = stat.lastIndexOf(')')
            if (i < 0) return null
            val f = stat.substring(i + 1).trim().split(' ')  // f[0]=estado (campo 3), f[1]=ppid, f[19]=starttime (campo 22)
            val ppid = f.getOrNull(1)?.toIntOrNull() ?: return null
            val st = f.getOrNull(19)?.toLongOrNull() ?: return null
            return ppid to st
        }

        fun parseMaps(maps: String): List<MapRegion> = maps.lineSequence().mapNotNull { l ->
            val t = l.trim().split(Regex("\\s+"), 6)
            if (t.size < 5) return@mapNotNull null
            val range = t[0].split('-')
            if (range.size != 2) return@mapNotNull null
            val lo = runCatching { java.lang.Long.parseUnsignedLong(range[0], 16) }.getOrNull() ?: return@mapNotNull null
            val hi = runCatching { java.lang.Long.parseUnsignedLong(range[1], 16) }.getOrNull() ?: return@mapNotNull null
            val off = runCatching { java.lang.Long.parseUnsignedLong(t[2], 16) }.getOrDefault(0L)
            MapRegion(lo, hi, t[1], off, t.getOrNull(5)?.trim()?.removeSuffix(" (deleted)") ?: "")
        }.toList()

        /** Todo el rango cae en UNA región (la primera que lo contiene) y esa tiene 'r'. */
        fun rangeReadable(regions: List<MapRegion>, addr: Long, len: Long): Boolean {
            if (len <= 0 || addr < 0 || addr + len < addr) return false
            val end = addr + len
            val r = regions.firstOrNull { addr >= it.lo && end <= it.hi } ?: return false
            return r.perms.startsWith("r")
        }

        /** Igual que clipRegions del agente: `after` sube el inicio, `to`=0 sin tope. */
        fun clipRegions(rs: List<Pair<Long, Long>>, from: Long, to: Long, after: Long): List<Pair<Long, Long>> {
            val lo0 = maxOf(from, after); val hi0 = if (to != 0L) to else Long.MAX_VALUE
            return rs.mapNotNull { (l, h) -> val lo = maxOf(l, lo0); val hi = minOf(h, hi0); if (hi > lo) lo to hi else null }
        }

        /** Posiciones (con solape) de [pat] en buf[0, n). */
        fun findAll(buf: ByteArray, n: Int, pat: ByteArray): List<Int> {
            val out = ArrayList<Int>()
            for (i in 0..n - pat.size) {
                if (buf[i] != pat[0]) continue
                var j = 1
                while (j < pat.size && buf[i + j] == pat[j]) j++
                if (j == pat.size) out += i
            }
            return out
        }

        /** Mismo criterio que moduleMatches del agente: sin '/' basename exacto; con '/' sufijo de ruta en un límite. */
        fun moduleMatches(path: String, spec: String): Boolean {
            if (spec.isEmpty()) return false
            if ('/' !in spec) return path.substringAfterLast('/') == spec
            if (!path.endsWith(spec)) return false
            val at = path.length - spec.length
            return at == 0 || spec[0] == '/' || path[at - 1] == '/' || path[at - 1] == '.'
        }
    }
}
