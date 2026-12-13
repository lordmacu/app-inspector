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

    // Copia (https://lordmacu.github.io/app-inspector/guias/protocolo/): u8 1, u8 banderas, str paso, u16 hijoRaíz, value raíz, u16 nNodos, nodos.
    private fun u16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    private fun u32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun str(t: String) = t.toByteArray().let { u32(it.size) + it }
    private fun vStr(t: String) = byteArrayOf(8, 0) + str(t)
    private fun vObj(sig: String, h: Int) = byteArrayOf(9) + str(sig) + u32(h)
    private fun field(name: String, type: String, child: Int, v: ByteArray) = str(name) + str(type) + u16(child) + v
    private fun txt(t: String) = WireValue.Str(t, false)

    @Test fun captureOneLine() {
        val tok = "Lcom/x/Token;"
        val copy = byteArrayOf(1, 0) + str("ret") + u16(0) + vObj(tok, 1) + u16(1) +
            str(tok) + u32(1) + u32(-1) + u16(3) +
            field("valor", "Ljava/lang/String;", 0xFFFF, vStr("tk-7f3a")) +
            field("expira", "J", 0xFFFF, byteArrayOf(3) + u32(5) + u32(0)) +
            field("perfil", "Lcom/x/Perfil;", 0xFFFF, vObj("Lcom/x/Perfil;", 2))
        val def = HookDef(0x4000, "capture", "cap.Sesion.iniciar")
        val h = Hook(1, 1, 0x4000, 1, 0, listOf(WireValue.IntV(3), WireValue.IntV(0), txt("()Lcom/x/Token;"), WireValue.Bytes(copy, false, copy.size.toLong())))
        assertEquals(
            "[capture] cap.Sesion.iniciar retorno omitidas=3 recortadas=0 ()Lcom/x/Token; ret=Token{valor=\"tk-7f3a\", expira=5, perfil=Perfil{…}}",
            TextFormat.captureLine(h, def),
        )
        // resumen: solo los contadores
        assertEquals(
            "[capture] cap.Sesion.iniciar resumen omitidas=7 recortadas=1",
            TextFormat.captureLine(Hook(1, 1, 0x4000, 0, 0, listOf(WireValue.IntV(7), WireValue.IntV(1))), def),
        )
        // texto largo: se corta en 2000 caracteres con …; con banderas, (recortada)
        val big = byteArrayOf(1, 4) + str("this") + u16(0) + vObj(tok, 1) + u16(1) +
            str(tok) + u32(1) + u32(-1) + u16(1) + field("valor", "Ljava/lang/String;", 0xFFFF, vStr("x".repeat(3000)))
        val line = TextFormat.captureLine(Hook(1, 1, 0x4000, 0, 0, listOf(WireValue.IntV(0), WireValue.IntV(1), txt("()V"), WireValue.Bytes(big, false, big.size.toLong()))), def)
        assertTrue(line, line.endsWith("xxx… (recortada)"))
        assertTrue(line.startsWith("[capture] cap.Sesion.iniciar entrada omitidas=0 recortadas=1 ()V this=Token{valor=\"xxx"))
        assertTrue(line.length < 2100)
        // arreglo primitivo: int[3][1, 2, …] copiado y int[10][…] sin copiar
        val ints = byteArrayOf(1, 0) + str("arg0") + u16(0) + byteArrayOf(10) + str("[I") + u32(3) + u32(9) + u16(1) +
            str("[I") + u32(9) + u32(3) + u16(2) +
            field("[0]", "I", 0xFFFF, byteArrayOf(2) + u32(1)) + field("[1]", "I", 0xFFFF, byteArrayOf(2) + u32(2))
        assertEquals("arg0=int[3][1, 2, …]", TextFormat.copyText(CopyCodec.decode(ints)).let { "arg0=$it" })
        val notCopied = byteArrayOf(1, 0) + str("ret") + u16(0xFFFF) + byteArrayOf(10) + str("[I") + u32(10) + u32(9) + u16(0)
        assertEquals("int[10][…]", TextFormat.copyText(CopyCodec.decode(notCopied)))
    }
}
