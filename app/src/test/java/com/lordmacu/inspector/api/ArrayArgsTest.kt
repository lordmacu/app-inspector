package com.lordmacu.inspector.api

import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.InputValueCodec
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ArrayArgsTest {
    private val none: suspend (String) -> Long = { fail("sin handles"); 0L }
    private fun conv(sig: String, json: String) = runBlocking { ArgParser.convert(sig, JsonArgs.parse(json), none) }
    private fun msg(f: () -> Unit): String = try { f(); fail("debía fallar"); "" } catch (e: ApiException) { e.message!! }

    @Test fun bytesFromBase64AndHex() {
        assertArrayEquals(byteArrayOf(1, 2, -1), (conv("([B)V", "[{\"bytes\":\"AQL/\"}]")[0] as InputValue.Bytes).v)
        assertArrayEquals(byteArrayOf(1, 2, -1), (conv("([B)V", "[{\"hex\":\"0102ff\"}, ]".replace(", ]", "]"))[0] as InputValue.Bytes).v)
        assertEquals(0, (conv("([B)V", "[{ \"hex\" : \"\" }]")[0] as InputValue.Bytes).v.size)
    }

    @Test fun intsLongsStrings() {
        assertArrayEquals(intArrayOf(1, -2), (conv("([I)V", "[{\"ints\":[1, -2]}]")[0] as InputValue.Ints).v)
        assertArrayEquals(longArrayOf(1L shl 40), (conv("([J)V", "[{\"longs\":[1099511627776]}]")[0] as InputValue.Longs).v)
        assertEquals(listOf("a", "b\"c"), (conv("([Ljava/lang/String;)V", "[{\"strings\":[\"a\",\"b\\\"c\"]}]")[0] as InputValue.Strings).v)
        assertEquals(0, (conv("([I)V", "[{\"ints\":[]}]")[0] as InputValue.Ints).v.size)
    }

    @Test fun typeMustMatchSignature() {
        assertTrue(msg { conv("(Ljava/lang/String;)V", "[{\"bytes\":\"AQ==\"}]") }.contains("byte[1]"))
        assertTrue(msg { conv("([I)V", "[{\"hex\":\"01\"}]") }.contains("byte[1]"))
        assertTrue(msg { conv("([J)V", "[{\"ints\":[1]}]") }.contains("int[1]"))
    }

    @Test fun badLiterals() {
        assertTrue(msg { JsonArgs.parse("[{\"hex\":\"abc\"}]") }.contains("pares"))
        assertTrue(msg { JsonArgs.parse("[{\"hex\":\"zz\"}]") }.contains("hexadecimales"))
        assertTrue(msg { JsonArgs.parse("[{\"bytes\":\"@@@@\"}]") }.contains("base64"))
        assertTrue(msg { JsonArgs.parse("[{\"ints\":[1.5]}]") }.contains("ints"))
        assertTrue(msg { JsonArgs.parse("[{\"ints\":[3000000000]}]") }.contains("32 bits"))
        assertTrue(msg { JsonArgs.parse("[{\"strings\":[1]}]") }.contains("textos"))
        assertTrue(msg { JsonArgs.parse("[{\"ints\":[1,]}]") }.isNotEmpty())
        assertTrue(msg { JsonArgs.parse("[{\"ints\":[1],\"x\":2}]") }.contains("una clave"))
        assertTrue(msg { JsonArgs.parse("[[1]]") }.contains("bytes"))
        assertTrue(msg { JsonArgs.parse("[{\"nada\":1}]") }.contains("bytes"))
    }

    @Test fun bigByteArrayRejected() {
        val hex = "00".repeat(JsonArgs.MAX_ARRAY_BYTES + 1)
        assertTrue(msg { JsonArgs.parse("[{\"hex\":\"$hex\"}]") }.contains("KiB"))
    }

    @Test fun refStillWorks() {
        assertEquals(listOf<JsonValue>(JsonValue.JRef("#12")), JsonArgs.parse("[{\"ref\":\"#12\"}]"))
    }

    @Test fun wireEncoding() {
        fun enc(v: InputValue) = ByteArrayOutputStream().also { InputValueCodec.encode(v, it) }.toByteArray().joinToString("") { "%02x".format(it) }
        assertEquals("0c030000000102ff", enc(InputValue.Bytes(byteArrayOf(1, 2, -1))))
        assertEquals("0d02000000ffffffff07000000", enc(InputValue.Ints(intArrayOf(-1, 7))))
        assertEquals("0e010000000100000000000000", enc(InputValue.Longs(longArrayOf(1))))
        assertEquals("0f01000000020000006869", enc(InputValue.Strings(listOf("hi"))))
    }
}
