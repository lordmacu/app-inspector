package com.lordmacu.inspector.state

import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.wire.AgentMessage.HeapObject
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.WireValue

/**
 * "Desde una vista, qué vigilar": de cada RecyclerView vivo toma su adapter y los campos con colecciones (List/Map/arreglo)
 * de la clase del adapter y sus superclases. Solo lecturas de campos del heap ([HeapSource.open]); no llama código de la app.
 */
object FromView {
    const val RECYCLER = "androidx.recyclerview.widget.RecyclerView"
    private const val LIST_ADAPTER = "androidx.recyclerview.widget.ListAdapter"
    private const val DIFFER = "androidx.recyclerview.widget.AsyncListDiffer"
    const val MAX_RECYCLERS = 20

    /** Clases y campos con nombres REALES (ya traducidos por el repo de memoria); [open] con índice = ese campo/elemento. */
    interface HeapSource {
        suspend fun find(realClass: String, max: Int): List<HeapObject>
        suspend fun open(handle: Long, index: Int?): HeapObject
    }

    data class Candidate(val recycler: String, val adapter: String, val field: String, val tipo: String, val size: Int?, val elemento: String?)
    data class Result(val recyclers: Int, val candidates: List<Candidate>, val listAdapter: Boolean)

    private val COLLECTION = Regex("""^(java\.util\.|androidx\.collection\.|android\.util\.|kotlin\.collections\.|com\.google\.common\.collect\.).*(List|Map|Set|Array|Queue|Deque|Collection)[A-Za-z0-9$]*$""")
    private val SIZE_FIELDS = listOf("size", "mSize", "_size", "count", "mCount")
    private val ARRAY_FIELDS = listOf("elementData", "mArray", "array", "mValues", "mElements")
    private val WRAPPED = listOf("list", "c", "m", "delegate")  // Collections$Unmodifiable*/Synchronized*

    private fun ref(o: HeapObject) = o.classSig + "@" + Integer.toHexString(o.hash)

    private fun isCollection(sig: String) = sig.startsWith("[") || COLLECTION.matches(sig)

    private fun elemClass(v: WireValue): String? = when (v) {
        is WireValue.Obj -> v.classSig
        is WireValue.Arr -> v.classSig
        is WireValue.Boxed -> v.classSig
        is WireValue.Str -> "java.lang.String"
        else -> null
    }

    /** Tamaño y clase del primer elemento de una colección (o arreglo) ya abierta; null si no se puede leer sin llamar código. */
    private suspend fun describe(src: HeapSource, o: HeapObject, depth: Int = 0): Pair<Int?, String?> {
        if (o.arrayLen != null) return o.arrayLen to firstOf(o)
        val size = o.fields.firstOrNull { it.name in SIZE_FIELDS && it.value is WireValue.IntV }?.let { (it.value as WireValue.IntV).v }
        val arr = o.fields.withIndex().firstOrNull { (_, f) -> f.name in ARRAY_FIELDS && f.value is WireValue.Arr }
        val first = arr?.let { (i, _) -> runCatching { firstOf(src.open(o.handle, i)) }.getOrNull() }
        if (size != null || first != null || depth >= 2) return size to first
        // envoltorio (unmodifiableList, synchronizedList…): un salto a la lista de dentro
        val w = o.fields.withIndex().firstOrNull { (_, f) -> f.name in WRAPPED && f.value is WireValue.Obj && isCollection((f.value as WireValue.Obj).classSig) }
            ?: return null to null
        return runCatching { describe(src, src.open(o.handle, w.index), depth + 1) }.getOrDefault(null to null)
    }

    private fun firstOf(a: HeapObject): String? = a.fields.firstNotNullOfOrNull { elemClass(it.value) }

    private suspend fun scan(src: HeapSource, rec: String, ad: HeapObject, owner: HeapObject, out: MutableList<Candidate>, hop: Boolean): Boolean {
        var list = false
        for ((i, f) in owner.fields.withIndex()) {
            val sig = when (val v = f.value) { is WireValue.Obj -> v.classSig; is WireValue.Arr -> v.classSig; else -> continue }
            val label = (f.owner ?: owner.classSig) + "." + f.name
            if (isCollection(sig)) {
                val (size, first) = runCatching { describe(src, src.open(owner.handle, i)) }.getOrDefault(null to null)
                out += Candidate(rec, ref(ad), label, sig, size, first)
            } else if (hop && sig == DIFFER) {
                list = true
                runCatching { src.open(owner.handle, i) }.getOrNull()?.let { scan(src, rec, ad, it, out, false) }
            }
        }
        return list || owner.fields.any { it.owner == LIST_ADAPTER }
    }

    suspend fun run(src: HeapSource, cls: String = RECYCLER): Result {
        val recs = src.find(cls, MAX_RECYCLERS)
        val out = ArrayList<Candidate>()
        var list = false
        for (r in recs) {
            val i = r.fields.indexOfFirst { it.name == "mAdapter" && it.value is WireValue.Obj }
            if (i < 0) continue
            val ad = runCatching { src.open(r.handle, i) }.getOrNull() ?: continue
            if (scan(src, ref(r), ad, ad, out, true)) list = true
        }
        return Result(recs.size, out, list)
    }

    fun json(r: Result, watched: List<String>, skipped: List<Pair<String, String>>, frameworks: String?, hint: String?): String =
        "{\"recyclers\":${r.recyclers},\"listAdapter\":${r.listAdapter},\"candidates\":" + r.candidates.joinToString(",", "[", "]") {
            "{\"recycler\":${Json.quote(it.recycler)},\"adapter\":${Json.quote(it.adapter)},\"field\":${Json.quote(it.field)},\"tipo\":${Json.quote(it.tipo)}," +
                "\"size\":${it.size ?: "null"},\"elemento\":${Json.quote(it.elemento)}}"
        } + ",\"watched\":" + watched.joinToString(",", "[", "]") { Json.quote(it) } +
            ",\"skipped\":" + skipped.joinToString(",", "[", "]") { "{\"id\":${Json.quote(it.first)},\"reason\":${Json.quote(it.second)}}" } +
            ",\"frameworks\":${Json.quote(frameworks)},\"hint\":${Json.quote(hint)}}"
}
