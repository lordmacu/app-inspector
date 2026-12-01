package com.lordmacu.inspector.mapping

import com.lordmacu.inspector.mapping.R8Mapping.Layout.F_FIELD
import com.lordmacu.inspector.mapping.R8Mapping.Layout.FLAGS
import com.lordmacu.inspector.mapping.R8Mapping.Layout.OB_E
import com.lordmacu.inspector.mapping.R8Mapping.Layout.OB_S
import com.lordmacu.inspector.mapping.R8Mapping.Layout.OBF
import com.lordmacu.inspector.mapping.R8Mapping.Layout.OR_E
import com.lordmacu.inspector.mapping.R8Mapping.Layout.OR_S
import com.lordmacu.inspector.mapping.R8Mapping.Layout.OWNER
import com.lordmacu.inspector.mapping.R8Mapping.Layout.REAL
import com.lordmacu.inspector.mapping.R8Mapping.Layout.SIG
import com.lordmacu.inspector.mapping.R8Mapping.Layout.STRIDE

data class RealMethod(val name: String, val sig: String)
data class ObfMethod(val classSig: String, val name: String, val sig: String)
data class ObfField(val name: String, val type: String)
/** [line] = línea real (o la ofuscada si el mapping no trae líneas para ese marco). */
data class RealFrame(val className: String, val method: String, val line: Int)

class Deobfuscator(private val m: R8Mapping) {
    private val byReal = IntArray(m.pool.count) { -1 }
    private val byObf = IntArray(m.pool.count) { -1 }

    init { for (c in 0 until m.classCount) { byReal[m.cReal[c]] = c; byObf[m.cObf[c]] = c } }

    val classCount get() = m.classCount

    private fun dotted(sig: String): String? =
        if (sig.length > 2 && sig[0] == 'L' && sig.endsWith(";")) sig.substring(1, sig.length - 1).replace('/', '.') else null

    private fun sigOf(dotted: String) = "L" + dotted.replace('.', '/') + ";"

    private fun idx(sig: String, table: IntArray): Int {
        val d = dotted(sig) ?: return -1
        val id = m.pool.lookup(d)
        return if (id < 0) -1 else table[id]
    }

    private fun translate(desc: String, toObf: Boolean): String {
        if (desc.indexOf('L') < 0) return desc
        val sb = StringBuilder(); var i = 0
        while (i < desc.length) {
            val ch = desc[i]
            if (ch == 'L') {
                val e = desc.indexOf(';', i)
                if (e < 0) { sb.append(desc, i, desc.length); break }
                val name = desc.substring(i + 1, e).replace('/', '.')
                val id = m.pool.lookup(name)
                val c = if (id < 0) -1 else (if (toObf) byReal else byObf)[id]
                val out = if (c < 0) name else m.pool.get((if (toObf) m.cObf else m.cReal)[c])
                sb.append('L').append(out.replace('.', '/')).append(';'); i = e + 1
            } else { sb.append(ch); i++ }
        }
        return sb.toString()
    }

    /** `translate` también sobre un descriptor de clase o arreglo (`[La/b;`). */
    fun realClass(obfSig: String): String = translate(obfSig, false)

    fun obfClass(realSig: String): String? =
        if (idx(realSig.trimStart('['), byReal) < 0) null else translate(realSig, true)

    private fun mem(c: Int, f: (Int) -> Boolean): Int {
        val first = m.cFirst[c]
        for (i in first until first + m.cCount[c]) if (f(i * STRIDE)) return i * STRIDE
        return -1
    }

    private fun isMethod(o: Int) = m.members[o + FLAGS] and F_FIELD == 0 && m.members[o + OWNER] < 0

    fun realMethod(obfClassSig: String, obfName: String, obfSig: String): RealMethod? {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfName)
        if (c < 0 || n < 0) return null
        val o = mem(c) { isMethod(it) && m.members[it + OBF] == n && translate(m.pool.get(m.members[it + SIG]), true) == obfSig }
        return if (o < 0) null else RealMethod(m.pool.get(m.members[o + REAL]), m.pool.get(m.members[o + SIG]))
    }

    fun realField(obfClassSig: String, obfName: String): String? {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfName)
        if (c < 0 || n < 0) return null
        val o = mem(c) { m.members[it + FLAGS] and F_FIELD != 0 && m.members[it + OBF] == n }
        return if (o < 0) null else m.pool.get(m.members[o + REAL])
    }

    fun obfMethod(realClassSig: String, realName: String, realSig: String): ObfMethod? {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName); val s = m.pool.lookup(realSig)
        if (c < 0 || n < 0 || s < 0) return null
        val o = mem(c) { isMethod(it) && m.members[it + REAL] == n && m.members[it + SIG] == s }
        if (o < 0) return null
        return ObfMethod(sigOf(m.pool.get(m.cObf[c])), m.pool.get(m.members[o + OBF]), translate(realSig, true))
    }

    fun obfField(realClassSig: String, realName: String, realType: String): ObfField? {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName); val t = m.pool.lookup(realType)
        if (c < 0 || n < 0 || t < 0) return null
        val o = mem(c) { m.members[it + FLAGS] and F_FIELD != 0 && m.members[it + REAL] == n && m.members[it + SIG] == t }
        return if (o < 0) null else ObfField(m.pool.get(m.members[o + OBF]), translate(realType, true))
    }

    /** Marcos reales de una línea ofuscada: varios si R8 inlineó (orden del archivo: callee primero). */
    fun frames(obfClassSig: String, obfMethod: String, line: Int): List<RealFrame> {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfMethod)
        if (c < 0 || n < 0) return emptyList()
        val first = m.cFirst[c]
        val ranged = ArrayList<RealFrame>(); val plain = LinkedHashSet<RealFrame>()
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (m.members[o + FLAGS] and F_FIELD != 0 || m.members[o + OBF] != n) continue
            val cls = if (m.members[o + OWNER] >= 0) m.pool.get(m.members[o + OWNER]) else m.pool.get(m.cReal[c])
            val name = m.pool.get(m.members[o + REAL])
            val os = m.members[o + OB_S]
            if (os < 0) { plain.add(RealFrame(cls, name, line)); continue }
            if (line < os || line > m.members[o + OB_E]) continue
            val rs = m.members[o + OR_S]; val re = m.members[o + OR_E]
            val l = when { rs < 0 -> line; re > rs -> minOf(re, rs + (line - os)); else -> rs }
            ranged.add(RealFrame(cls, name, l))
        }
        return if (ranged.isNotEmpty()) ranged else plain.toList()
    }

    /** Pares (nombre real, nombre ofuscado), ambos con puntos; para traducir filtros. */
    internal fun forEachClass(f: (real: String, obf: String) -> Unit) {
        for (c in 0 until m.classCount) f(m.pool.get(m.cReal[c]), m.pool.get(m.cObf[c]))
    }

    internal fun classByReal(dotted: String): String? {
        val id = m.pool.lookup(dotted); if (id < 0 || byReal[id] < 0) return null
        return m.pool.get(m.cObf[byReal[id]])
    }

    /** Clases por paquete ofuscado y todos sus ancestros ("a.b" cuenta también a "a.b.c.X"); se calcula una vez. */
    internal val obfTotals: Map<String, Int> by lazy {
        val t = HashMap<String, Int>()
        for (c in 0 until m.classCount) {
            val n = m.pool.get(m.cObf[c]); var d = n.lastIndexOf('.')
            while (d > 0) { val p = n.substring(0, d); t.merge(p, 1, Int::plus); d = p.lastIndexOf('.') }
        }
        t
    }
}
