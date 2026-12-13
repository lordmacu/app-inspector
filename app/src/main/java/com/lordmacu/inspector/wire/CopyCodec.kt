package com.lordmacu.inspector.wire

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Copia de un objeto tomada por un gancho `capture` (contenido de un BYTES del HOOK, https://lordmacu.github.io/app-inspector/guias/protocolo/).
 * [flags]: 1 tiempo, 2 bytes, 4 nodos, 8 campos/elementos, 16 error JNI (algo se recortó). [rootNode] null = raíz no copiada.
 */
data class ObjCopy(
    val step: String, val flags: Int, val root: WireValue, val rootNode: Int?, val nodes: List<CopyNode>,
    /** Nodos que anuncia la cabecera. */
    val declaredNodes: Int = nodes.size,
    /** true si la copia llegó cortada: cabecera incompleta o menos nodos que [declaredNodes]. */
    val truncated: Boolean = false,
    /** Bytes de sobra tras el último nodo (se toleran, como en los mensajes: un agente nuevo puede añadir campos). */
    val extraBytes: Int = 0,
)
data class CopyNode(val classSig: String, val hash: Int, val arrayLen: Int?, val fields: List<CopyField>)
/** [child] null = hijo no copiado (recortado o fuera del prefijo). */
data class CopyField(val name: String, val type: String, val child: Int?, val value: WireValue, val owner: String? = null)

object CopyCodec {
    private const val NO_CHILD = 0xFFFF

    /**
     * Decodifica cualquier prefijo de una copia: los nodos incompletos quedan fuera y los hijos que faltan pasan a null;
     * [ObjCopy.truncated] avisa si faltó algo. Lanza [ProtocolException] solo ante corrupción: versión distinta de 1, tag de
     * valor desconocido, BOXED demasiado anidado o largo de cadena/bytes negativo (un largo que excede lo que hay es corte).
     */
    fun decode(bytes: ByteArray): ObjCopy {
        if (bytes.isNotEmpty() && bytes[0].toInt() != 1) throw ProtocolException("versión de copia desconocida: ${bytes[0]}")
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var step = ""; var flags = 0; var rootChild = NO_CHILD; var root: WireValue = WireValue.Unreadable; var declared = 0
        try {
            b.get()
            flags = b.get().toInt() and 0xFF
            step = WireDecoder.str(b)
            rootChild = u16(b)
            root = WireDecoder.value(b)
            declared = u16(b)
        } catch (_: BufferUnderflowException) {
            return ObjCopy(step, flags, root, null, emptyList(), 0, truncated = true)
        }
        val raw = ArrayList<Pair<CopyNode, List<Int>>>()
        try {
            repeat(declared) { raw.add(node(b)) }
        } catch (_: BufferUnderflowException) {
        }
        val n = raw.size
        fun ok(c: Int) = c.takeIf { it != NO_CHILD && it < n }
        val nodes = raw.map { (node, children) ->
            node.copy(fields = node.fields.mapIndexed { i, f -> f.copy(child = ok(children[i])) })
        }
        return ObjCopy(step, flags, root, ok(rootChild), nodes, declared, truncated = n < declared, extraBytes = if (n == declared) b.remaining() else 0)
    }

    private fun node(b: ByteBuffer): Pair<CopyNode, List<Int>> {
        val sig = WireDecoder.str(b); val hash = b.int; val al = b.int
        val children = ArrayList<Int>()
        val fields = ArrayList<CopyField>()
        repeat(u16(b)) {
            val name = WireDecoder.str(b); val type = WireDecoder.str(b); val child = u16(b)
            children.add(child)
            fields.add(CopyField(name, type, child, WireDecoder.value(b)))
        }
        if (al < -1) throw ProtocolException("largoArreglo inválido: $al")
        return CopyNode(sig, hash, if (al == -1) null else al, fields) to children
    }

    private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF
}
