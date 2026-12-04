package com.lordmacu.inspector.mapping

import com.lordmacu.inspector.mapping.R8Mapping.Layout.F_FIELD
import com.lordmacu.inspector.mapping.R8Mapping.Layout.F_INLINED
import com.lordmacu.inspector.mapping.R8Mapping.Layout.RSIG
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
    private val byReal = IntArray(m.cpool.count) { -1 }
    private val byObf = IntArray(m.cpool.count) { -1 }

    init { for (c in 0 until m.classCount) { byReal[m.cReal[c]] = c; byObf[m.cObf[c]] = c } }

    val classCount get() = m.classCount

    /** Veces que se armó [methodIndex] (los tests comprueban que es una sola pasada por instancia). */
    internal var methodIndexBuilds = 0; private set

    // Una pasada perezosa: las líneas de método encadenadas por nombre real (en orden de archivo) con su clase. mentioned y
    // obfMethodHosted recorren solo las líneas de ese nombre, no todo el mapping (un plan de presets hace ~20 consultas).
    private class MethodIndex(val head: IntArray, val next: IntArray, val cls: IntArray)
    private val methodIndex by lazy {
        methodIndexBuilds++
        val head = IntArray(m.pool.count) { -1 }; val next = IntArray(m.members.size / STRIDE); val cls = IntArray(next.size)
        for (c in m.classCount - 1 downTo 0) for (i in m.cFirst[c] + m.cCount[c] - 1 downTo m.cFirst[c]) {  // de atrás adelante: cadenas en orden de archivo
            val o = i * STRIDE
            if (m.members[o + FLAGS] and F_FIELD != 0) continue
            next[i] = head[m.members[o + REAL]]; head[m.members[o + REAL]] = i; cls[i] = c
        }
        MethodIndex(head, next, cls)
    }
    private val removed by lazy { BooleanArray(m.classCount) { m.cpool.get(m.cObf[it]).startsWith(REMOVED) } }

    /** Nombres reales de clase que contienen [q] (sin distinguir mayúsculas), hasta [limit]; recorre todo el mapping: llamar fuera del hilo principal. */
    fun realClassNames(q: String, limit: Int = 8): List<String> {
        if (q.isBlank()) return emptyList()
        val out = ArrayList<String>()
        for (c in 0 until m.classCount) {
            val n = m.cpool.get(m.cReal[c])
            if (n.contains(q, ignoreCase = true)) { out += n; if (out.size >= limit) break }
        }
        return out
    }

    private fun dotted(sig: String): String? =
        if (sig.length > 2 && sig[0] == 'L' && sig.endsWith(";")) sig.substring(1, sig.length - 1).replace('/', '.') else null

    private fun sigOf(dotted: String) = "L" + dotted.replace('.', '/') + ";"

    private fun idx(sig: String, table: IntArray): Int {
        val d = dotted(sig) ?: return -1
        val id = m.cpool.lookup(d)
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
                val id = m.cpool.lookup(name)
                val c = if (id < 0) -1 else (if (toObf) byReal else byObf)[id]
                val out = if (c < 0) name else m.cpool.get((if (toObf) m.cObf else m.cReal)[c])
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

    /** Cuerpo propio del método: ni campo, ni marco calificado de otra clase, ni callee inlineado en otro método. */
    private fun isMethod(o: Int) = m.members[o + FLAGS] and (F_FIELD or F_INLINED) == 0 && m.members[o + OWNER] < 0

    /** Como [isMethod] pero también el calificado sin rango (R8 fusionó la clase: el método vive en la ofuscada con otro dueño real). Solo dirección ofuscado→real. */
    private fun isHostedMethod(o: Int) = m.members[o + FLAGS] and (F_FIELD or F_INLINED) == 0 && (m.members[o + OWNER] < 0 || m.members[o + OB_S] < 0)

    private fun isField(o: Int) = m.members[o + FLAGS] and F_FIELD != 0 && m.members[o + OWNER] < 0

    /** Firma/tipo ofuscado real: la residual si R8 la dio, si no la traducción de la real. */
    private fun obfSigOf(o: Int): String =
        if (m.members[o + RSIG] >= 0) m.pool.get(m.members[o + RSIG]) else translate(m.pool.get(m.members[o + SIG]), true)

    /** El método existe pero solo como callee inlineado en otro (no se puede enganchar). */
    fun isInlined(realClassSig: String, realName: String, realSig: String): Boolean {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName); val s = m.pool.lookup(realSig)
        if (c < 0 || n < 0 || s < 0) return false
        val first = m.cFirst[c]
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (m.members[o + FLAGS] and F_INLINED != 0 && m.members[o + REAL] == n && m.members[o + SIG] == s) return true
        }
        return false
    }

    /** R8 quitó la clase (`R8$$REMOVED$$CLASS$$N`): no existe en el dex. */
    fun isRemoved(realClassSig: String): Boolean {
        val c = idx(realClassSig, byReal)
        return c >= 0 && removed[c]
    }

    fun realMethod(obfClassSig: String, obfName: String, obfSig: String): RealMethod? {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfName)
        if (c < 0 || n < 0) return null
        val o = mem(c) { isHostedMethod(it) && m.members[it + OBF] == n && obfSigOf(it) == obfSig }
        return if (o < 0) null else RealMethod(m.pool.get(m.members[o + REAL]), m.pool.get(m.members[o + SIG]))
    }

    /** Métodos reales que R8 dejó con el mismo nombre ofuscado en la clase (sobrecargas y métodos ajenos). */
    fun realMethodsNamed(obfClassSig: String, obfName: String): List<RealMethod> {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfName)
        if (c < 0 || n < 0) return emptyList()
        val first = m.cFirst[c]; val out = ArrayList<RealMethod>()
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (isHostedMethod(o) && m.members[o + OBF] == n) out.add(RealMethod(m.pool.get(m.members[o + REAL]), m.pool.get(m.members[o + SIG])))
        }
        return out
    }

    fun realField(obfClassSig: String, obfName: String): String? {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfName)
        if (c < 0 || n < 0) return null
        val o = mem(c) { isField(it) && m.members[it + OBF] == n }
        return if (o < 0) null else m.pool.get(m.members[o + REAL])
    }

    fun obfMethod(realClassSig: String, realName: String, realSig: String): ObfMethod? {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName); val s = m.pool.lookup(realSig)
        if (c < 0 || n < 0 || s < 0) return null
        val o = mem(c) { isMethod(it) && m.members[it + REAL] == n && m.members[it + SIG] == s }
        if (o < 0) return null
        return ObfMethod(sigOf(m.cpool.get(m.cObf[c])), m.pool.get(m.members[o + OBF]), obfSigOf(o))
    }

    /**
     * Método de una clase que R8 fusionó en otra (la clase real ya no tiene entrada propia): el mapping lo escribe como
     * `Dueño.método(...) -> x` bajo la clase destino. Devuelve el de la clase destino; solo cuerpos propios (no callees inlineados).
     */
    fun obfMethodHosted(realClassSig: String, realName: String, realSig: String): ObfMethod? {
        val owner = dotted(realClassSig) ?: return null
        val ow = m.pool.lookup(owner); val n = m.pool.lookup(realName); val s = m.pool.lookup(realSig)
        if (ow < 0 || n < 0 || s < 0) return null
        val x = methodIndex
        var i = x.head[n]
        while (i >= 0) {
            val o = i * STRIDE; val c = x.cls[i]
            if (!removed[c] && m.members[o + OWNER] == ow && m.members[o + SIG] == s && !inlinedAt(c, i))
                return ObfMethod(sigOf(m.cpool.get(m.cObf[c])), m.pool.get(m.members[o + OBF]), obfSigOf(o))
            i = x.next[i]
        }
        return null
    }

    /** Callee inlineado: marcado por el parser, o la línea siguiente repite rango y nombre (llamador escrito `:N:N`, que el parser no marca). */
    private fun inlinedAt(c: Int, i: Int): Boolean {
        val o = i * STRIDE
        if (m.members[o + FLAGS] and F_INLINED != 0) return true
        if (m.members[o + OB_S] < 0 || i + 1 >= m.cFirst[c] + m.cCount[c]) return false
        val p = o + STRIDE
        return m.members[p + FLAGS] and F_FIELD == 0 && m.members[p + OB_S] == m.members[o + OB_S] &&
            m.members[p + OB_E] == m.members[o + OB_E] && m.members[p + OBF] == m.members[o + OBF]
    }

    /** ¿Alguna línea nombra el método (cuerpo propio, inlineado u hospedado, en cualquier clase)? Si no, R8 no lo tocó por nombre. */
    fun mentioned(realClassSig: String, realName: String, realSig: String): Boolean {
        val owner = dotted(realClassSig) ?: return false
        val ow = m.pool.lookup(owner); val n = m.pool.lookup(realName); val s = m.pool.lookup(realSig)
        if (n < 0 || s < 0) return false
        val own = idx(realClassSig, byReal); val x = methodIndex
        var i = x.head[n]
        while (i >= 0) {
            val o = i * STRIDE; val mo = m.members[o + OWNER]
            if (m.members[o + SIG] == s && (if (mo < 0) x.cls[i] == own else mo == ow)) return true
            i = x.next[i]
        }
        return false
    }

    fun obfField(realClassSig: String, realName: String, realType: String): ObfField? {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName); val t = m.pool.lookup(realType)
        if (c < 0 || n < 0 || t < 0) return null
        val o = mem(c) { isField(it) && m.members[it + REAL] == n && m.members[it + SIG] == t }
        return if (o < 0) null else ObfField(m.pool.get(m.members[o + OBF]), obfSigOf(o))
    }

    /** Campos de la clase real llamados [realName], de cualquier tipo (miembro: ve los privados del mapping); más de uno = ambiguo. */
    fun obfFieldsNamed(realClassSig: String, realName: String): List<ObfField> {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName)
        if (c < 0 || n < 0) return emptyList()
        val first = m.cFirst[c]; val out = ArrayList<ObfField>()
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (isField(o) && m.members[o + REAL] == n) out.add(ObfField(m.pool.get(m.members[o + OBF]), obfSigOf(o)))
        }
        return out
    }

    /** Todas las sobrecargas del método real [realName] (cada una con su nombre y firma ofuscados). */
    fun obfMethods(realClassSig: String, realName: String): List<ObfMethod> {
        val c = idx(realClassSig, byReal); val n = m.pool.lookup(realName)
        if (c < 0 || n < 0) return emptyList()
        val first = m.cFirst[c]; val out = ArrayList<ObfMethod>()
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (isMethod(o) && m.members[o + REAL] == n) out.add(ObfMethod(sigOf(m.cpool.get(m.cObf[c])), m.pool.get(m.members[o + OBF]), obfSigOf(o)))
        }
        return out
    }

    /** Marcos reales de una línea ofuscada ([rangedOnly]: solo con rango de línea; sirve para posiciones dex pc): varios si R8 inlineó (orden del archivo: callee primero). */
    fun frames(obfClassSig: String, obfMethod: String, line: Int, rangedOnly: Boolean = false): List<RealFrame> {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfMethod)
        if (c < 0 || n < 0) return emptyList()
        val first = m.cFirst[c]
        val ranged = ArrayList<RealFrame>(); val plain = LinkedHashSet<RealFrame>()
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (m.members[o + FLAGS] and F_FIELD != 0 || m.members[o + OBF] != n) continue
            val cls = if (m.members[o + OWNER] >= 0) m.pool.get(m.members[o + OWNER]) else m.cpool.get(m.cReal[c])
            val name = m.pool.get(m.members[o + REAL])
            val os = m.members[o + OB_S]
            if (os < 0) { plain.add(RealFrame(cls, name, line)); continue }
            if (line < os || line > m.members[o + OB_E]) continue
            val rs = m.members[o + OR_S]; val re = m.members[o + OR_E]
            val l = when { rs < 0 -> line; re > rs -> minOf(re, rs + (line - os)); else -> rs }
            ranged.add(RealFrame(cls, name, l))
        }
        return if (ranged.isNotEmpty() || rangedOnly) ranged else plain.toList()
    }

    /** Métodos reales que se ofuscaron a [obfMethod] en la clase (sin línea; incluye callees inlineados), sin repetidos. */
    fun candidates(obfClassSig: String, obfMethod: String): List<RealFrame> {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfMethod)
        if (c < 0 || n < 0) return emptyList()
        val first = m.cFirst[c]; val out = LinkedHashSet<RealFrame>()
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (m.members[o + FLAGS] and F_FIELD != 0 || m.members[o + OBF] != n) continue
            val cls = if (m.members[o + OWNER] >= 0) m.pool.get(m.members[o + OWNER]) else m.cpool.get(m.cReal[c])
            out.add(RealFrame(cls, m.pool.get(m.members[o + REAL]), 0))
        }
        return out.toList()
    }

    /** `fileName` del mapping (p. ej. `Validador.kt`) de una clase real con puntos, o null. */
    fun sourceFile(realDotted: String): String? {
        val id = m.cpool.lookup(realDotted); if (id < 0 || byReal[id] < 0) return null
        val s = m.cSource[byReal[id]]
        return if (s < 0) null else m.pool.get(s)
    }

    /**
     * ¿El método ofuscado (clase, nombre) tiene un nombre real (su clase, su método, o el de un callee inlineado y su
     * clase dueña) que contiene [text]? Se consulta por cada método de la sesión: no recorre todo el mapping.
     */
    fun matchesReal(obfClassSig: String, obfName: String, text: String): Boolean {
        val c = idx(obfClassSig, byObf); val n = m.pool.lookup(obfName)
        if (c < 0 || n < 0) return false
        if (m.cpool.get(m.cReal[c]).contains(text, ignoreCase = true)) return true
        val first = m.cFirst[c]
        for (i in first until first + m.cCount[c]) {
            val o = i * STRIDE
            if (m.members[o + FLAGS] and F_FIELD != 0 || m.members[o + OBF] != n) continue
            if (m.pool.get(m.members[o + REAL]).contains(text, ignoreCase = true)) return true
            if (m.members[o + OWNER] >= 0 && m.pool.get(m.members[o + OWNER]).contains(text, ignoreCase = true)) return true
        }
        return false
    }

    /** Pares (nombre real, nombre ofuscado), ambos con puntos; para traducir filtros. */
    internal fun forEachClass(f: (real: String, obf: String) -> Unit) {
        for (c in 0 until m.classCount) { val o = m.cpool.get(m.cObf[c]); if (!o.startsWith(REMOVED)) f(m.cpool.get(m.cReal[c]), o) }
    }

    /** Clases por paquete ofuscado y todos sus ancestros ("a.b" cuenta también a "a.b.c.X"); se calcula una vez. */
    internal val obfTotals: Map<String, Int> by lazy {
        val t = HashMap<String, Int>()
        for (c in 0 until m.classCount) {
            val n = m.cpool.get(m.cObf[c]); if (n.startsWith(REMOVED)) continue
            var d = n.lastIndexOf('.')
            while (d > 0) { val p = n.substring(0, d); t.merge(p, 1, Int::plus); d = p.lastIndexOf('.') }
        }
        t
    }

    private companion object { const val REMOVED = "R8\$\$REMOVED\$\$" }
}
