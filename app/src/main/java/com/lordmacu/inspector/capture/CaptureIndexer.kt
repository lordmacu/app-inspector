package com.lordmacu.inspector.capture

import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Filas de búsqueda de las copias de una captura: (ruta, texto en minúsculas) por cada String, BYTES y nombre real de clase. */
object CaptureIndexer {
    /** Tope de filas por captura (la copia llega a 1024 nodos con hasta 512 campos cada uno). */
    const val MAX_ROWS = 4000

    fun texts(copies: List<ObjCopy>, names: NameResolver): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>() // la ruta es única por captura (clave primaria); gana la primera
        fun put(path: String, text: String) { if (out.size < MAX_ROWS) out.putIfAbsent(path, text) }
        for (c in copies) {
            val seen = HashSet<Int>()
            fun value(path: String, v: WireValue, child: Int?) {
                if (out.size >= MAX_ROWS) return
                when (v) {
                    // un String cortado se indexa con lo que llegó (Str.truncated no cambia el texto buscable)
                    is WireValue.Str -> put(path, v.text.lowercase())
                    is WireValue.Bytes -> put(path, bytesText(v.data))
                    is WireValue.Obj -> put(path, names.cls(v.classSig).lowercase())
                    is WireValue.Arr -> put(path, names.cls(v.classSig).lowercase())
                    is WireValue.Boxed -> { // clase + valor (Integer 42, String...): el valor es el texto buscable
                        put(path, names.cls(v.classSig).lowercase())
                        when (val b = v.value) {
                            is WireValue.Str, is WireValue.Bytes -> value("$path.valor", b, null)
                            is WireValue.IntV -> put("$path.valor", b.v.toString())
                            is WireValue.LongV -> put("$path.valor", b.v.toString())
                            is WireValue.BoolV -> put("$path.valor", b.v.toString())
                            is WireValue.CharV -> put("$path.valor", b.v.toString().lowercase())
                            is WireValue.FloatV -> put("$path.valor", b.v.toString())
                            is WireValue.DoubleV -> put("$path.valor", b.v.toString())
                            else -> {}
                        }
                    }
                    else -> {}
                }
                if (child == null || !seen.add(child)) return
                val n = c.nodes.getOrNull(child) ?: return
                val used = HashMap<String, Int>()
                for (f in n.fields) {
                    // CopyField no trae la clase que declara el campo: un campo sombreado (mismo nombre) lleva #2, #3…
                    val k = used.merge(f.name, 1, Int::plus)!!
                    val nm = if (k == 1) f.name else "${f.name}#$k"
                    val p = if (n.arrayLen != null) "$path[${nm.removeSurrounding("[", "]")}]" else "$path.$nm"
                    value(p, f.value, f.child)
                }
            }
            value(c.step, c.root, c.rootNode)
        }
        return out.map { it.key to it.value }
    }

    private fun bytesText(b: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b)).toString().lowercase()
    } catch (_: CharacterCodingException) { b.joinToString("") { "%02x".format(it) } }
}
