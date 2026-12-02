package com.lordmacu.inspector.mapping

import java.io.BufferedReader
import java.io.Reader

/** Pool de cadenas UTF-8 en un solo arreglo de bytes (sin objetos por cadena): acota la memoria con 200 000 clases. */
internal class StringPool {
    private var arena = ByteArray(1 shl 16)
    private var len = 0
    private var offs = IntArray(1 shl 12)
    private var table = IntArray(1 shl 13) // id + 1; 0 = vacío
    var count = 0; private set

    private fun hash(b: ByteArray, o: Int, n: Int): Int {
        var h = -2128831035
        for (i in o until o + n) h = (h xor b[i].toInt()) * 16777619
        return h xor (h ushr 15)
    }

    private fun same(id: Int, b: ByteArray): Boolean {
        val o = offs[id]
        if (offs[id + 1] - o != b.size) return false
        for (i in b.indices) if (arena[o + i] != b[i]) return false
        return true
    }

    private fun find(s: String, add: Boolean): Int {
        val b = s.toByteArray(Charsets.UTF_8)
        var slot = hash(b, 0, b.size) and (table.size - 1)
        while (true) {
            val e = table[slot]
            if (e == 0) break
            if (same(e - 1, b)) return e - 1
            slot = (slot + 1) and (table.size - 1)
        }
        if (!add) return -1
        if (len + b.size > arena.size) arena = arena.copyOf(maxOf(arena.size * 2, len + b.size))
        if (count + 2 > offs.size) offs = offs.copyOf(offs.size * 2)
        System.arraycopy(b, 0, arena, len, b.size)
        offs[count] = len; len += b.size; count++; offs[count] = len
        table[slot] = count
        if (count * 4 > table.size * 3) rehash()
        return count - 1
    }

    private fun rehash() {
        val t = IntArray(table.size * 2)
        for (id in 0 until count) {
            var slot = hash(arena, offs[id], offs[id + 1] - offs[id]) and (t.size - 1)
            while (t[slot] != 0) slot = (slot + 1) and (t.size - 1)
            t[slot] = id + 1
        }
        table = t
    }

    fun intern(s: String) = find(s, true)
    fun lookup(s: String) = find(s, false)
    fun get(id: Int) = String(arena, offs[id], offs[id + 1] - offs[id], Charsets.UTF_8)
    fun trim() { arena = arena.copyOf(len); offs = offs.copyOf(count + 1) }
}

/**
 * Índice de un `mapping.txt` de R8 en arreglos de enteros (clases y miembros contiguos por clase).
 * Miembro = [STRIDE] enteros: nombre real, nombre ofuscado, descriptor real (o tipo del campo), rango ofuscado
 * (ini, fin; -1 = sin rango), rango original (ini, fin; -1 = sin línea), banderas, clase dueña del marco calificado (-1 = la misma),
 * y firma/tipo residual (`residualsignature`, -1 = ninguna).
 */
class R8Mapping private constructor(
    internal val pool: StringPool, internal val cpool: StringPool,
    internal val cReal: IntArray, internal val cObf: IntArray,
    internal val cFirst: IntArray, internal val cCount: IntArray,
    /** Por clase: id (en [pool]) del `fileName` de `# {"id":"sourceFile",…}`, o -1. */
    internal val cSource: IntArray,
    internal val members: IntArray,
    /** Líneas que no se pudieron interpretar (se cuentan, no abortan). */
    val brokenLines: Int,
) {
    val classCount: Int get() = cReal.size

    internal object Layout {
        const val STRIDE = 10
        const val REAL = 0; const val OBF = 1; const val SIG = 2
        const val OB_S = 3; const val OB_E = 4; const val OR_S = 5; const val OR_E = 6
        const val FLAGS = 7; const val OWNER = 8; const val RSIG = 9
        const val F_FIELD = 1
        /** Marco inlineado: el cuerpo del método está en la línea siguiente con el mismo rango (R8). */
        const val F_INLINED = 2
    }

    companion object {
        private const val STRIDE = Layout.STRIDE
        private const val RESIDUAL = "# {\"id\":\"com.android.tools.r8.residualsignature\""
        private const val SOURCE_FILE = "# {\"id\":\"sourceFile\",\"fileName\":\""
        private const val SIG_KEY = "\"signature\":\""

        fun parse(r: Reader): R8Mapping = try { parseImpl(r) } catch (e: OutOfMemoryError) {
            throw IllegalArgumentException("el mapping es demasiado grande para la memoria disponible", e)
        }

        private fun parseImpl(r: Reader): R8Mapping {
            val pool = StringPool(); val cpool = StringPool() // los nombres de clase van aparte: los índices por nombre quedan pequeños
            var cReal = IntArray(1024); var cObf = IntArray(1024); var cFirst = IntArray(1024); var cSource = IntArray(1024)
            var nc = 0
            var mem = IntArray(STRIDE * 4096); var nm = 0
            var broken = 0
            var inClass = false
            val br = if (r is BufferedReader) r else BufferedReader(r, 1 shl 16)
            while (true) {
                val line = br.readLine() ?: break
                val t = line.trim()
                if (t.isEmpty()) continue
                if (t[0] == '#') {
                    if (inClass && t.startsWith(SOURCE_FILE)) {
                        val e = t.indexOf('"', SOURCE_FILE.length)
                        if (e > SOURCE_FILE.length) cSource[nc - 1] = pool.intern(t.substring(SOURCE_FILE.length, e))
                        continue
                    }
                    if (inClass && nm > cFirst[nc - 1] && line[0].isWhitespace() && t.startsWith(RESIDUAL)) {
                        val a = t.indexOf(SIG_KEY)
                        val e = if (a < 0) -1 else t.indexOf('"', a + SIG_KEY.length)
                        if (e > 0) mem[(nm - 1) * STRIDE + Layout.RSIG] = pool.intern(t.substring(a + SIG_KEY.length, e))
                    }
                    continue
                }
                if (!line[0].isWhitespace()) { // clase: real -> ofuscado:
                    val a = t.indexOf(" -> ")
                    if (a <= 0 || !t.endsWith(":") || t.length - 1 <= a + 4) { broken++; inClass = false; continue }
                    val real = t.substring(0, a); val obf = t.substring(a + 4, t.length - 1).trim()
                    if (real.contains(' ') || obf.isEmpty() || obf.contains(' ')) { broken++; inClass = false; continue }
                    if (nc == cReal.size) { cReal = cReal.copyOf(nc * 2); cObf = cObf.copyOf(nc * 2); cFirst = cFirst.copyOf(nc * 2); cSource = cSource.copyOf(nc * 2) }
                    cReal[nc] = cpool.intern(real); cObf[nc] = cpool.intern(obf); cFirst[nc] = nm; cSource[nc] = -1; nc++
                    inClass = true
                    continue
                }
                if (!inClass) { broken++; continue }
                if (nm * STRIDE + STRIDE > mem.size) mem = mem.copyOf(mem.size * 2)
                val pr = parseMember(t, pool, mem, nm * STRIDE)
                if (pr == 0) { broken++; continue }
                if (pr == 2 && nm > cFirst[nc - 1]) { // callee inlineado: la línea siguiente repite rango y nombre con una sola posición
                    val p = (nm - 1) * STRIDE; val c = nm * STRIDE
                    if (mem[p + Layout.OB_S] >= 0 && mem[p + Layout.OB_S] == mem[c + Layout.OB_S] &&
                        mem[p + Layout.OB_E] == mem[c + Layout.OB_E] && mem[p + Layout.OBF] == mem[c + Layout.OBF] &&
                        mem[p + Layout.FLAGS] and Layout.F_FIELD == 0) mem[p + Layout.FLAGS] = mem[p + Layout.FLAGS] or Layout.F_INLINED
                }
                nm++
            }
            pool.trim(); cpool.trim()
            val first = cFirst.copyOf(nc)
            val cnt = IntArray(nc) { (if (it + 1 < nc) first[it + 1] else nm) - first[it] }
            return R8Mapping(pool, cpool, cReal.copyOf(nc), cObf.copyOf(nc), first, cnt, cSource.copyOf(nc), mem.copyOf(nm * STRIDE), broken)
        }

        /** Un entero decimal desde [from]; devuelve (valor shl 32) or siguiente, o -1. */
        private fun num(s: String, from: Int): Long {
            var i = from; var v = 0L
            while (i < s.length && s[i] in '0'..'9' && v < 1_000_000_000L) { v = v * 10 + (s[i] - '0'); i++ }
            return if (i == from) -1 else (v shl 32) or i.toLong()
        }

        private fun next(n: Long) = (n and 0xffffffffL).toInt()

        /** 0 = rota, 1 = bien, 2 = bien y con una sola posición original (`:N`). */
        private fun parseMember(t: String, pool: StringPool, m: IntArray, o: Int): Int {
            val a = t.lastIndexOf(" -> ")
            if (a <= 0) return 0
            val obf = t.substring(a + 4).trim()
            if (obf.isEmpty() || obf.contains(' ')) return 0
            val left = t.substring(0, a)
            var obS = -1; var obE = -1; var pos = 0
            if (left[0] in '0'..'9') {
                val n1 = num(left, 0); if (n1 < 0 || left.getOrNull(next(n1)) != ':') return 0
                val n2 = num(left, next(n1) + 1); if (n2 < 0 || left.getOrNull(next(n2)) != ':') return 0
                obS = (n1 shr 32).toInt(); obE = (n2 shr 32).toInt(); pos = next(n2) + 1
            }
            val rest = left.substring(pos)
            val paren = rest.indexOf('(')
            m[o + Layout.OBF] = pool.intern(obf); m[o + Layout.OB_S] = obS; m[o + Layout.OB_E] = obE
            m[o + Layout.OR_S] = -1; m[o + Layout.OR_E] = -1; m[o + Layout.OWNER] = -1; m[o + Layout.RSIG] = -1
            if (paren < 0) { // campo: tipo nombre
                val sp = rest.lastIndexOf(' ')
                if (sp <= 0 || sp == rest.length - 1) return 0
                var fname = rest.substring(sp + 1)
                val fdot = fname.lastIndexOf('.')
                if (fdot > 0) { m[o + Layout.OWNER] = pool.intern(fname.substring(0, fdot)); fname = fname.substring(fdot + 1) }
                m[o + Layout.REAL] = pool.intern(fname)
                m[o + Layout.SIG] = pool.intern(toDesc(rest.substring(0, sp)))
                m[o + Layout.FLAGS] = Layout.F_FIELD
                return 1
            }
            val close = rest.indexOf(')', paren)
            if (close < 0) return 0
            val head = rest.substring(0, paren); val sp = head.lastIndexOf(' ')
            if (sp <= 0 || sp == head.length - 1) return 0
            var name = head.substring(sp + 1)
            val dot = name.lastIndexOf('.')
            if (dot > 0) { m[o + Layout.OWNER] = pool.intern(name.substring(0, dot)); name = name.substring(dot + 1) }
            val args = rest.substring(paren + 1, close)
            val sb = StringBuilder("(")
            if (args.isNotEmpty()) for (p in args.split(',')) sb.append(toDesc(p.trim()))
            sb.append(')').append(toDesc(head.substring(0, sp)))
            m[o + Layout.REAL] = pool.intern(name); m[o + Layout.SIG] = pool.intern(sb.toString()); m[o + Layout.FLAGS] = 0
            val tail = rest.substring(close + 1)
            var single = false
            if (tail.isNotEmpty()) {
                if (tail[0] != ':') return 0
                val n1 = num(tail, 1); if (n1 < 0) return 0
                m[o + Layout.OR_S] = (n1 shr 32).toInt(); m[o + Layout.OR_E] = m[o + Layout.OR_S]
                single = next(n1) >= tail.length
                if (!single) {
                    if (tail[next(n1)] != ':') return 0
                    val n2 = num(tail, next(n1) + 1); if (n2 < 0 || next(n2) != tail.length) return 0
                    m[o + Layout.OR_E] = (n2 shr 32).toInt()
                }
            }
            return if (single) 2 else 1
        }

        /** Tipo Java (`int[]`, `a.b.C`) → descriptor JVM. */
        internal fun toDesc(type: String): String {
            var n = type; var dims = 0
            while (n.endsWith("[]")) { dims++; n = n.substring(0, n.length - 2) }
            val base = when (n) {
                "int" -> "I"; "long" -> "J"; "boolean" -> "Z"; "byte" -> "B"; "char" -> "C"
                "short" -> "S"; "float" -> "F"; "double" -> "D"; "void" -> "V"
                else -> "L" + n.replace('.', '/') + ";"
            }
            return "[".repeat(dims) + base
        }
    }
}
