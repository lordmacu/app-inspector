package com.lordmacu.inspector.api

import com.lordmacu.inspector.wire.InputValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ArgParserTest {
    private val noHandles: suspend (String) -> Long = { fail("no debe resolver handles"); 0L }

    private fun conv(sig: String, json: String, resolve: suspend (String) -> Long = noHandles) =
        runBlocking { ArgParser.convert(sig, JsonArgs.parse(json), resolve) }

    @Test fun jsonToSignatureTypes() {
        assertEquals(
            listOf(InputValue.I(1), InputValue.J(2), InputValue.Z(true), InputValue.Str("x")),
            conv("(IJZLjava/lang/String;)V", "[1, 2, true, \"x\"]"),
        )
        assertEquals(listOf(InputValue.D(1.5), InputValue.F(2.5f), InputValue.C('c'), InputValue.Null), conv("(DFCLjava/lang/String;)V", "[1.5, 2.5, \"c\", null]"))
        assertEquals(listOf(InputValue.S(7), InputValue.B(-1)), conv("(SB)V", "[7, -1]"))
    }

    @Test fun stringForObjectParam() {
        assertEquals(listOf(InputValue.Str("hola")), conv("(Ljava/lang/Object;)V", "[\"hola\"]"))
        assertEquals(listOf(InputValue.Str("hola")), conv("(Ljava/lang/CharSequence;)V", "[\"hola\"]"))
        assertEquals(listOf(InputValue.Boxed("Ljava/lang/Integer;", InputValue.I(5))), conv("(Ljava/lang/Object;)V", "[5]"))
        assertEquals(listOf(InputValue.Boxed("Ljava/lang/Long;", InputValue.J(5))), conv("(Ljava/lang/Long;)V", "[5]"))
    }

    @Test fun handleAndClassAtHash() {
        val asked = ArrayList<String>()
        val r = conv("(Lx/Tok;Lx/Tok;)V", "[\"#12\", \"x.Tok@1a2b\"]") { asked += it; if (it == "#12") 12L else 99L }
        assertEquals(listOf(InputValue.Handle(12), InputValue.Handle(99)), r)
        assertEquals(listOf("#12", "x.Tok@1a2b"), asked)
        // para un String el "#12" es texto, no un handle
        assertEquals(listOf(InputValue.Str("#12")), conv("(Ljava/lang/String;)V", "[\"#12\"]"))
    }

    @Test fun badTypeSpanishError() {
        fun err(sig: String, json: String) = try { conv(sig, json); fail(); "" } catch (e: ApiException) { e.message!! }
        assertEquals("El argumento 1 debe ser de tipo int y llegó \"x\"", err("(I)V", "[\"x\"]"))
        assertEquals("El argumento 1 debe ser de tipo int y llegó 3000000000", err("(I)V", "[3000000000]"))
        assertEquals("El argumento 1 debe ser de tipo int y llegó 1.5", err("(I)V", "[1.5]"))
        assertTrue(err("(Lx/Tok;)V", "[\"hola\"]").startsWith("El argumento 1 debe ser un objeto de tipo x.Tok"))
        assertEquals("Ese método pide 2 argumento(s) y llegaron 1", err("(II)V", "[1]"))
    }

    @Test fun jsonArgsParser() {
        assertEquals(emptyList<JsonValue>(), JsonArgs.parse(" [ ] "))
        assertEquals(
            listOf(JsonValue.JInt(-3), JsonValue.JDec(1.5e2), JsonValue.JStr("a\"b\\né"), JsonValue.JBool(false), JsonValue.JNull),
            JsonArgs.parse("[-3, 1.5e2, \"a\\\"b\\\\n\\u00e9\", false, null]"),
        )
        for (bad in listOf("", "5", "[1,", "[1 2]", "[{}]", "[[1]]", "[\"x]", "[01]", "[1] x", "[tru]", "[99999999999999999999]")) {
            try { JsonArgs.parse(bad); fail(bad) } catch (e: ApiException) { assertTrue(bad, e.message!!.startsWith("Argumentos inválidos") || bad == "") }
        }
    }

    @Test fun refFormIsAnObjectEvenForObjectParams() {
        val asked = ArrayList<String>()
        val args = JsonArgs.parse("[{\"ref\":\"#12\"}, {\"ref\": \"x.Tok@1a2b\"}, \"#12\"]")
        assertEquals(listOf(JsonValue.JRef("#12"), JsonValue.JRef("x.Tok@1a2b"), JsonValue.JStr("#12")), args)
        val r = runBlocking { ArgParser.convert("(Ljava/lang/Object;Ljava/lang/Comparable;Ljava/lang/Object;)V", args) { asked += it; asked.size.toLong() * 10 } }
        // los dos {"ref"} se resuelven a handle; el "#12" suelto sigue siendo texto
        assertEquals(listOf(InputValue.Handle(10), InputValue.Handle(20), InputValue.Str("#12")), r)
        try { JsonArgs.parse("[{\"ref\":\"hola\"}]"); fail() } catch (e: ApiException) { assertTrue(e.message!!.startsWith("Argumentos inválidos")) }
        try { conv("(I)V", "[{\"ref\":\"#1\"}]"); fail() } catch (e: ApiException) { assertTrue(e.message!!.contains("objeto")) }
    }
}
