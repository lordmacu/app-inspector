package com.lordmacu.inspector.wire

import com.lordmacu.inspector.wire.AgentMessage.*
import org.junit.Assert.*
import org.junit.Test

class TextFormatTest {
    private val defs = mapOf(4L to MethodDef(4, "Lcom/x/Steps;", "parse", "(Ljava/lang/String;)V"))

    @Test fun enter() {
        val m = Enter(1, 2, 1, 4, listOf(WireValue.Str("hola", false)))
        assertEquals("  -> com.x.Steps.parse(\"hola\")", TextFormat.line(m, defs))
    }

    @Test fun exitVoidAndValue() {
        assertEquals("<- com.x.Steps.parse", TextFormat.line(Exit(1, 2, 0, 4, false, WireValue.Void), defs))
        assertEquals(
            "  <- com.x.Steps.parse = 5 !exception",
            TextFormat.line(Exit(1, 2, 1, 4, true, WireValue.IntV(5)), defs),
        )
    }

    @Test fun values() {
        assertEquals("\"ab\"…", TextFormat.value(WireValue.Str("ab", true)))
        assertEquals("Y@ff", TextFormat.value(WireValue.Obj("Lcom/x/Y;", 255)))
        assertEquals("null", TextFormat.value(WireValue.Null))
    }

    @Test fun bytesShowLengthAndFirst32InHex() {
        assertEquals("bytes[2] 6869", TextFormat.value(WireValue.Bytes("hi".toByteArray(), false, 2)))
        assertEquals("bytes[0]", TextFormat.value(WireValue.Bytes(ByteArray(0), false, 0)))
        val forty = ByteArray(40) { it.toByte() }
        val hex32 = (0 until 32).joinToString("") { "%02x".format(it) }
        assertEquals("bytes[40] $hex32…", TextFormat.value(WireValue.Bytes(forty, false, 40)))
        // Truncado por el agente: N es el largo original y se marca.
        assertEquals("bytes[1000] 0aff…", TextFormat.value(WireValue.Bytes(byteArrayOf(10, -1), true, 1000)))
        assertEquals("bytes[4294967295] 01…", TextFormat.value(WireValue.Bytes(byteArrayOf(1), true, 0xFFFFFFFFL)))
    }

    @Test fun nonTraceMessagesHaveNoLine() {
        assertNull(TextFormat.line(Dropped(1), defs))
    }

    @Test fun hookLines() {
        val hd = mapOf(1 to HookDef(1, "net", "tls.read"), 2 to HookDef(2, "prefs", "put"))
        assertEquals(
            "[net] tls.read #77 bytes[2] 6869",
            TextFormat.hookLine(Hook(1, 1, 1, 1, 77, listOf(WireValue.Bytes("hi".toByteArray(), false, 2))), hd),
        )
        assertEquals(
            "[prefs] put clave=valor",
            TextFormat.hookLine(Hook(1, 1, 2, 0, 0, listOf(WireValue.Str("clave", false), WireValue.Str("valor", false))), hd),
        )
        assertEquals("[?] hook#9", TextFormat.hookLine(Hook(1, 1, 9, 0, 0, emptyList()), hd))
    }

    @Test fun prefsThreeValuesSqlDurationAndThrew() {
        val hd = mapOf(2 to HookDef(2, "prefs", "prefs.put"), 3 to HookDef(3, "sql", "sql.exec"))
        fun s(t: String) = WireValue.Str(t, false)
        assertEquals(
            "[prefs] prefs.put clave=valor (fx.xml)",
            TextFormat.hookLine(Hook(1, 1, 2, 0, 0, listOf(s("clave"), s("valor"), s("/data/x/shared_prefs/fx.xml"))), hd),
        )
        assertEquals(
            "[prefs] prefs.remove clave (fx.xml)",
            TextFormat.hookLine(Hook(1, 1, 4, 0, 0, listOf(s("clave"), s("/data/x/shared_prefs/fx.xml"))), hd + (4 to HookDef(4, "prefs", "prefs.remove"))),
        )
        assertEquals(
            "[sql] sql.exec INSERT INTO t VALUES(?) [7] 0.42 ms ok",
            TextFormat.hookLine(Hook(1, 1, 3, 1, 0, listOf(s("INSERT INTO t VALUES(?)"), s("[7]"), WireValue.DoubleV(0.4237), s("ok"))), hd),
        )
        assertEquals(
            "[sql] sql.exec x <?> lanzó excepción",
            TextFormat.hookLine(Hook(1, 1, 3, 1, 0, listOf(s("x"), WireValue.Null, WireValue.Unreadable, s("threw"))), hd),
        )
    }

    @Test fun hookLineEscapesControlChars() {
        val hd = mapOf(2 to HookDef(2, "prefs", "put"))
        val line = TextFormat.hookLine(Hook(1, 1, 2, 0, 0, listOf(WireValue.Str("k\n2", false), WireValue.Str("v\u0001\t", false))), hd)
        assertEquals("[prefs] put k\\n2=v\\u0001\\t", line)
    }
}
