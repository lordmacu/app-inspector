package com.lordmacu.inspector.wire

import org.junit.Assert.*
import org.junit.Test

class CopyCodecTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Misma copia dorada que agent/test/memwire_test.cpp "copia dorada" (122 bytes).
    private val golden = hex(
        "01 00 03000000 726574 0000 09 03000000 4c613b 01000000 0100 03000000 4c613b 01000000 ffffffff 0300 " +
            "01000000 78 01000000 49 ffff 02 07000000 01000000 73 12000000 4c6a6176612f6c616e672f537472696e673b ffff 08 00 01000000 6b " +
            "02000000 796f 03000000 4c613b 0000 09 03000000 4c613b 01000000",
    )

    @Test fun goldenDecodes() {
        assertEquals(122, golden.size)
        val c = CopyCodec.decode(golden)
        assertEquals("ret", c.step); assertEquals(0, c.rootNode); assertEquals(WireValue.Obj("La;", 1), c.root)
        val n = c.nodes.single()
        assertEquals("La;", n.classSig); assertNull(n.arrayLen)
        assertEquals(listOf("x", "s", "yo"), n.fields.map { it.name })
        assertEquals(WireValue.IntV(7), n.fields[0].value); assertNull(n.fields[0].child)
        assertEquals(WireValue.Str("k", false), n.fields[1].value)
        assertEquals(0, n.fields[2].child)
    }

    @Test fun flagsMapped() {
        assertEquals(0, CopyCodec.decode(golden).flags)
        assertEquals(5, CopyCodec.decode(golden.copyOf().also { it[1] = 5 }).flags)
    }

    private fun u32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun s(t: String) = u32(t.length) + t.toByteArray()
    private fun obj(h: Int) = byteArrayOf(9) + s("La;") + u32(h)

    /** Nodo con un int y un hijo (0xFFFF = ninguno). */
    private fun node(child: Int) = s("La;") + u32(1) + u32(-1) + byteArrayOf(2, 0) +
        s("n") + s("I") + byteArrayOf(-1, -1, 2) + u32(1) +
        s("h") + s("La;") + byteArrayOf(child.toByte(), (child shr 8).toByte()) + obj(1)

    @Test fun anyPrefixKeepsCompleteNodes() {
        val full = byteArrayOf(1, 0) + s("this") + byteArrayOf(0, 0) + obj(1) + byteArrayOf(3, 0) +
            node(1) + node(2) + node(0xFFFF)
        assertEquals(3, CopyCodec.decode(full).nodes.size)
        val nodeLen = node(0).size
        val headerLen = full.size - 3 * nodeLen
        for (len in 0..full.size) {
            val c = CopyCodec.decode(full.copyOf(len))
            val expected = if (len < headerLen) 0 else (len - headerLen) / nodeLen
            assertEquals("len=$len", expected, c.nodes.size)
            for (n in c.nodes) assertTrue(n.fields[1].child.let { it == null || it < c.nodes.size })
            if (len >= headerLen) assertEquals(if (expected > 0) 0 else null, c.rootNode)
        }
        // Sin el último nodo, el hijo del nodo 1 (nodo 2) falta.
        assertNull(CopyCodec.decode(full.copyOf(full.size - 1)).nodes[1].fields[1].child)
    }

    @Test fun goldenFieldDetails() {
        val c = CopyCodec.decode(golden)
        val n = c.nodes.single()
        assertEquals(1, n.hash)
        assertEquals(listOf("I", "Ljava/lang/String;", "La;"), n.fields.map { it.type })
        assertNull(n.fields[1].child)
        assertEquals(1, c.declaredNodes); assertFalse(c.truncated)
    }

    @Test fun truncatedFlagAndHeaderKeepsStep() {
        val c = CopyCodec.decode(golden.copyOf(golden.size - 1))
        assertTrue(c.truncated); assertEquals(1, c.declaredNodes); assertEquals(0, c.nodes.size); assertEquals("ret", c.step)
        val h = CopyCodec.decode(golden.copyOf(12))  // corta dentro de la cabecera, ya leído el paso
        assertTrue(h.truncated); assertEquals("ret", h.step)
        assertTrue(CopyCodec.decode(ByteArray(0)).truncated)
        val extra = CopyCodec.decode(golden + byteArrayOf(0, 0))  // bytes de sobra: se toleran, no es un corte
        assertFalse(extra.truncated); assertEquals(2, extra.extraBytes)
    }

    @Test fun versionMismatchThrows() {
        assertThrows(ProtocolException::class.java) { CopyCodec.decode(golden.copyOf().also { it[0] = 2 }) }
    }

    @Test fun corruptionThrowsInsteadOfTruncating() {
        // El tag del value de x (INT = 2) va justo después de `ffff`, tras el tipo "I".
        val at = golden.indices.first { golden[it] == 0x49.toByte() && golden[it + 1] == 0xFF.toByte() } + 3
        assertEquals(2, golden[at].toInt())
        assertThrows(ProtocolException::class.java) { CopyCodec.decode(golden.copyOf().also { it[at] = 99 }) }
    }

    @Test fun hostileBodiesDoNotAllocateOrThrow() {
        val header = byteArrayOf(1, 0) + s("r") + byteArrayOf(-1, -1, 1)   // raíz null
        val huge = CopyCodec.decode(header + byteArrayOf(-1, -1))            // declared = 65535, cuerpo vacío
        assertEquals(65535, huge.declaredNodes); assertTrue(huge.truncated); assertEquals(0, huge.nodes.size)
        val bigStr = CopyCodec.decode(header + byteArrayOf(1, 0) + u32(0x7FFFFFFF))  // largo gigante = corte
        assertTrue(bigStr.truncated)
        val manyFields = CopyCodec.decode(header + byteArrayOf(1, 0) + s("La;") + u32(1) + u32(-1) + byteArrayOf(-1, -1))
        assertTrue(manyFields.truncated); assertEquals(0, manyFields.nodes.size)
        assertThrows(ProtocolException::class.java) { CopyCodec.decode(header + byteArrayOf(1, 0) + u32(-7)) }
    }
}
