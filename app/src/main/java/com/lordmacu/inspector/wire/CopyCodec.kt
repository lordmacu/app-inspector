package com.lordmacu.inspector.wire

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Copia de un objeto tomada por un gancho `capture` (contenido de un BYTES del HOOK, docs/protocol.md).
 * [flags]: 1 tiempo, 2 bytes, 4 nodos, 8 campos/elementos, 16 error JNI (algo se recortó). [rootNode] null = raíz no copiada.
 */
data class ObjCopy(val step: String, val flags: Int, val root: WireValue, val rootNode: Int?, val nodes: List<CopyNode>)
data class CopyNode(val classSig: String, val hash: Int, val arrayLen: Int?, val fields: List<CopyField>)
/** [child] null = hijo no copiado (recortado o fuera del prefijo). */
data class CopyField(val name: String, val type: String, val child: Int?, val value: WireValue)

object CopyCodec {
    private const val NO_CHILD = 0xFFFF

    /** Decodifica cualquier prefijo de una copia: los nodos incompletos quedan fuera y los hijos que faltan pasan a null. */
    fun decode(bytes: ByteArray): ObjCopy {
        if (bytes.isNotEmpty() && bytes[0].toInt() != 1) throw ProtocolException("versión de copia desconocida: ${bytes[0]}")
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val step: String; val flags: Int; val rootChild: Int; val root: WireValue; val declared: Int
        try {
            b.get()
            flags = b.get().toInt() and 0xFF
            step = WireDecoder.str(b)
            rootChild = u16(b)
            root = WireDecoder.value(b)
            declared = u16(b)
        } catch (e: Exception) { // prefijo más corto que la cabecera (también `str` con largo cortado)
            if (e !is BufferUnderflowException && e !is ProtocolException) throw e
            return ObjCopy("", 0, WireValue.Unreadable, null, emptyList())
        }
        val raw = ArrayList<Pair<CopyNode, List<Int>>>()
        try {
            repeat(declared) { raw.add(node(b)) }
        } catch (_: BufferUnderflowException) {
        } catch (_: ProtocolException) {
        }
        val n = raw.size
        fun ok(c: Int) = c.takeIf { it != NO_CHILD && it < n }
        val nodes = raw.map { (node, children) ->
            node.copy(fields = node.fields.mapIndexed { i, f -> f.copy(child = ok(children[i])) })
        }
        return ObjCopy(step, flags, root, ok(rootChild), nodes)
    }

    private fun node(b: ByteBuffer): Pair<CopyNode, List<Int>> {
        val sig = WireDecoder.str(b); val hash = b.int; val al = b.int
        val children = ArrayList<Int>()
        val fields = List(u16(b)) {
            val name = WireDecoder.str(b); val type = WireDecoder.str(b); val child = u16(b)
            children.add(child)
            CopyField(name, type, child, WireDecoder.value(b))
        }
        return CopyNode(sig, hash, if (al == -1) null else al, fields) to children
    }

    private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF
}
