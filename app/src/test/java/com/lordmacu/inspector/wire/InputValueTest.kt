package com.lordmacu.inspector.wire

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class InputValueTest {
    private fun enc(v: InputValue) = ByteArrayOutputStream().also { InputValueCodec.encode(v, it) }.toByteArray()
    private fun dec(b: ByteArray) = InputValueCodec.decode(ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN))
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun goldenPerKind() {
        val cases = listOf(
            InputValue.Null to "00",
            InputValue.I(42) to "01 2a000000",
            InputValue.J(-1) to "02 ffffffffffffffff",
            InputValue.F(1f) to "03 0000803f",
            InputValue.D(1.0) to "04 000000000000f03f",
            InputValue.Z(true) to "05 01",
            InputValue.C('A') to "06 4100",
            InputValue.B(-2) to "07 fe",
            InputValue.S(300) to "08 2c01",
            InputValue.Str("hi") to "09 02000000 6869",
            InputValue.Handle(5) to "0a 0500000000000000",
            InputValue.Boxed("Ljava/lang/Integer;", InputValue.I(7)) to
                "0b 13000000 4c6a6176612f6c616e672f496e74656765723b 01 07000000",
        )
        for ((v, h) in cases) {
            assertArrayEquals(h, hex(h), enc(v))
            assertEquals(v, dec(hex(h)))
        }
    }

    @Test
    fun boxedRoundTrip() {
        val v = InputValue.Boxed("Ljava/lang/Boolean;", InputValue.Z(false))
        assertEquals(v, dec(enc(v)))
    }

    @Test
    fun nestedBoxedRejected() {
        val inner = ByteArrayOutputStream()
        InputValueCodec.encode(InputValue.Boxed("Ljava/lang/Integer;", InputValue.I(1)), inner)
        val raw = hex("0b 02000000 4c62") + inner.toByteArray() // boxed dentro de boxed
        try { dec(raw); fail() } catch (_: ProtocolException) {}
        try { InputValueCodec.encode(InputValue.Boxed("La;", InputValue.Boxed("Lb;", InputValue.I(1))), ByteArrayOutputStream()); fail() } catch (_: IllegalArgumentException) {}
        try { dec(hex("0b 02000000 4c62 09 00000000")); fail() } catch (_: ProtocolException) {}
    }

    @Test
    fun badInputRejected() {
        try { dec(hex("63")); fail() } catch (_: ProtocolException) {}
        try { dec(hex("01 2a")); fail() } catch (_: ProtocolException) {}
    }
}
