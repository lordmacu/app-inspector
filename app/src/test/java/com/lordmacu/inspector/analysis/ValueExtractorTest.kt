package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Exit
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ValueExtractorTest {
    @Test fun docidRoundTrip() {
        val d = ValueExtractor.docid(123_456_789L, 2, 301)
        assertEquals(Triple(123_456_789L, 2, 301), ValueExtractor.decode(d))
    }

    @Test fun thresholds() {
        fun t(v: WireValue) = ValueExtractor.text(v)
        assertEquals(null, t(WireValue.Str("ab", false))); assertEquals("abc", t(WireValue.Str("abc", false)))
        assertEquals(null, t(WireValue.IntV(42))); assertEquals("123", t(WireValue.IntV(123)))
        assertEquals(null, t(WireValue.LongV(-99))); assertEquals("-100", t(WireValue.LongV(-100)))
    }

    @Test fun printableBytesIndexed() {
        assertEquals("hola mundo", ValueExtractor.text(WireValue.Bytes("hola mundo".toByteArray(), false, 10)))
    }

    @Test fun binaryBytesSkipped() {
        assertEquals(null, ValueExtractor.text(WireValue.Bytes(ByteArray(20) { (it * 37 + 128).toByte() }, false, 20)))
    }

    @Test fun boxedUnwrapped() {
        assertEquals("fx-1234", ValueExtractor.text(WireValue.Boxed("Lj;", WireValue.Boxed("Lj;", WireValue.Str("fx-1234", false)))))
    }

    @Test fun eventsGiveArgRolesAndReturnRole() {
        val e = ValueExtractor.fromEvent(5, Enter(1, 1, 0, 1, listOf(WireValue.IntV(1), WireValue.Str("fx-origen-7731", false))))
        assertEquals(listOf(Triple(5L, 0, 1)), e.map { ValueExtractor.decode(it.docid) })
        val x = ValueExtractor.fromEvent(6, Exit(1, 1, 0, 1, false, WireValue.Str("fx-origen-7731", false)))
        assertEquals(255, ValueExtractor.decode(x.single().docid).third)
    }

    @Test fun hooksSrc1() {
        val d = ValueExtractor.fromHook(9, Hook(1, 1, 3, 1, 0, listOf(WireValue.Str("token-abc", false))))
        assertEquals(Triple(9L, 1, 255), ValueExtractor.decode(d.single().docid))
    }

    @Test fun exitWithSeveralValuesUsesTheRealReturn() {
        fun roles(name: String?, vararg v: String) = ValueExtractor.fromHook(9, Hook(1, 1, 3, 1, 0, v.map { WireValue.Str(it, false) }), name)
            .map { ValueExtractor.decode(it.docid).third to it.text }
        // Cipher.update/doFinal: {entrada, salida} -> la entrada es argumento, la salida el retorno (antes: entrada = "retorno")
        assertEquals(listOf(0 to "claro-entrada", 255 to "cifrado-salida"), roles("crypto.final", "claro-entrada", "cifrado-salida"))
        // prefs.get: {clave, valor, archivo} -> el valor leído es el retorno (antes: la clave, y el valor no se indexaba)
        assertEquals(listOf(0 to "auth_token", 255 to "tok-9f2a", 2 to "/data/x.xml"), roles("prefs.get", "auth_token", "tok-9f2a", "/data/x.xml"))
        // resto (sql.exec, sin nombre): igual que antes, el primer valor textual es el retorno
        assertEquals(listOf(255 to "SELECT 1"), roles("sql.exec", "SELECT 1", "args", "ok"))
        assertEquals(listOf(255 to "SELECT 1"), roles(null, "SELECT 1", "args"))
    }

    @Test fun exchangeGivesUrlAndDecodedBodies() {
        val x = HttpExchange(
            1, "GET", "https://127.0.0.1:8443/token", 200, listOf("Accept" to "*/*"), listOf("Content-Type" to "application/json"),
            ByteArray(0), "{\"token\":\"fx-red-5521\"}".toByteArray(), 1, 2, false,
        )
        val d = ValueExtractor.fromExchange(77, x).associate { ValueExtractor.decode(it.docid).third to it.text }
        assertTrue(d.getValue(300).contains("/token")); assertTrue(d.getValue(301).contains("fx-red-5521"))
        assertEquals(2, d.size)
    }

    @Test fun hugeValueIsCapped() {
        val big = Exit(1, 1, 0, 1, false, WireValue.Str("a".repeat(500_000), true))
        assertEquals(ValueExtractor.MAX_TEXT, ValueExtractor.fromEvent(1, big).single().text.length)
    }

    @Test fun utf8BytesDecodedAndTruncatedTailTolerated() {
        val t = "{\"n\":\"café olé\"}".toByteArray(Charsets.UTF_8)
        assertEquals("{\"n\":\"café olé\"}", ValueExtractor.text(WireValue.Bytes(t, false, t.size.toLong())))
        val cut = "hola mundo cruel café".toByteArray(Charsets.UTF_8).let { it.copyOf(it.size - 1) }  // parte la é
        assertEquals("hola mundo cruel caf", ValueExtractor.text(WireValue.Bytes(cut, true, 99)))
    }

    @Test fun perMessageBudgetIsEnforced() {
        val args = List(10) { WireValue.Str("a".repeat(ValueExtractor.MAX_TEXT), false) }
        val total = ValueExtractor.fromEvent(1, Enter(1, 1, 0, 1, args)).sumOf { it.text.length }
        assertEquals(ValueExtractor.MAX_MSG_TEXT, total)
    }
}
