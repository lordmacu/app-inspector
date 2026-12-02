package com.lordmacu.inspector.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun bytes(vararg i: Int) = ByteArray(i.size) { i[it].toByte() }

class ProtobufRawTest {
    @Test fun `varint`() {
        val f = ProtobufRaw.decode(bytes(0x08, 0x96, 0x01))!!
        assertEquals(1, f[0].number)
        assertEquals(ProtoValue.Varint(150), f[0].value)
    }

    @Test fun `texto y anidado`() {
        val msg = bytes(0x12, 0x07) + "testing".toByteArray() + bytes(0x1a, 0x03, 0x08, 0x96, 0x01)
        val f = ProtobufRaw.decode(msg)!!
        assertEquals("testing", (f[0].value as ProtoValue.Bytes).text)
        val nested = (f[1].value as ProtoValue.Bytes).nested!!
        assertEquals(ProtoValue.Varint(150), nested[0].value)
        assertTrue(ProtobufRaw.render(f).contains("3 {\n  1: 150\n}"))
    }

    @Test fun `fixed32 y fixed64`() {
        val msg = bytes(0x0d, 0x78, 0x56, 0x34, 0x12, 0x11, 1, 0, 0, 0, 0, 0, 0, 0x80)
        val f = ProtobufRaw.decode(msg)!!
        assertEquals(ProtoValue.Fixed32(0x12345678), f[0].value)
        assertEquals(ProtoValue.Fixed64(Long.MIN_VALUE or 1), f[1].value)
    }

    @Test fun `no protobuf devuelve null`() {
        assertNull(ProtobufRaw.decode(bytes(0x0b)))
        assertNull(ProtobufRaw.decode(bytes(0x12, 0x09, 1)))
    }

    @Test fun `gRPC con prefijo de 5 bytes`() {
        val body = bytes(0, 0, 0, 0, 3) + bytes(0x08, 0x96, 0x01)
        val txt = ProtobufRaw.renderGrpc(body)
        assertNotNull(txt)
        assertTrue(txt!!.contains("1: 150"))
    }

    @Test fun `1 MiB de campos de 2 bytes se corta por presupuesto`() {
        val big = ByteArray(1 shl 20) { if (it % 2 == 0) 0x08 else 0x01 }
        val t0 = System.nanoTime()
        assertNull(ProtobufRaw.decode(big))
        val n = big.size
        val grpc = bytes(0, n ushr 24, (n ushr 16) and 0xff, (n ushr 8) and 0xff, n and 0xff) + big
        val txt = ProtobufRaw.renderGrpc(grpc)!!
        assertTrue(txt.startsWith("(truncado"))
        if (com.lordmacu.inspector.PerfGate.on) assertTrue((System.nanoTime() - t0) / 1_000_000 < 2000)
        // justo en el tope sigue decodificando
        assertEquals(ProtobufRaw.MAX_FIELDS, ProtobufRaw.decode(big.copyOf(2 * ProtobufRaw.MAX_FIELDS))!!.size)
    }

    @Test fun `el presupuesto es compartido por la recursion`() {
        // 3 { 600 x (1: 1) } repetido 20 veces = 12 020 campos en total
        val inner = ByteArray(1200) { if (it % 2 == 0) 0x08 else 0x01 }
        val one = bytes(0x1a, 0xb0, 0x09) + inner
        var msg = ByteArray(0)
        repeat(20) { msg += one }
        assertNull(ProtobufRaw.decode(msg))
        assertNotNull(ProtobufRaw.decode(msg.copyOf(one.size * 16)))
    }
}
