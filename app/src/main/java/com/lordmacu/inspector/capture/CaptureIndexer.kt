package com.lordmacu.inspector.capture

import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Filas de búsqueda de las copias de una captura: (ruta, texto en minúsculas) por cada String, BYTES y nombre real de clase. */
object CaptureIndexer {
    fun texts(copies: List<ObjCopy>, names: NameResolver): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>() // la ruta es única por captura (clave primaria); gana la primera
        for (c in copies) {
            val seen = HashSet<Int>()
            fun value(path: String, v: WireValue, child: Int?) {
                when (v) {
                    is WireValue.Str -> out.putIfAbsent(path, v.text.lowercase())
                    is WireValue.Bytes -> out.putIfAbsent(path, bytesText(v.data))
                    is WireValue.Obj -> out.putIfAbsent(path, names.cls(v.classSig).lowercase())
                    is WireValue.Arr -> out.putIfAbsent(path, names.cls(v.classSig).lowercase())
                    is WireValue.Boxed -> out.putIfAbsent(path, names.cls(v.classSig).lowercase())
                    else -> {}
                }
                if (child == null || !seen.add(child)) return
                val n = c.nodes.getOrNull(child) ?: return
                for (f in n.fields) {
                    val p = if (n.arrayLen != null) "$path[${f.name.removeSurrounding("[", "]")}]" else "$path.${f.name}"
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
