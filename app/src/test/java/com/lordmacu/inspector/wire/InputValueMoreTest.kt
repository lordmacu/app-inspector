package com.lordmacu.inspector.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class InputValueMoreTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun dec(b: ByteArray) = InputValueCodec.decode(ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN))

    @Test
    fun booleanOnlyZeroOrOne() {
        assertEquals(InputValue.Z(true), dec(hex("05 01")))
        try { dec(hex("05 02")); fail() } catch (_: ProtocolException) {}
    }

    @Test
    fun boxedClassMustMatchPrimitive() {
        try { dec(hex("0b 13000000 4c6a6176612f6c616e672f496e74656765723b 02 0700000000000000")); fail() } catch (_: ProtocolException) {}
        try { dec(hex("0b 01000000 41 01 07000000")); fail() } catch (_: ProtocolException) {}
        try { InputValueCodec.encode(InputValue.Boxed("Ljava/lang/Integer;", InputValue.J(1)), ByteArrayOutputStream()); fail() } catch (_: IllegalArgumentException) {}
    }
}
