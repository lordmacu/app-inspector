package com.lordmacu.inspector.wire

import com.lordmacu.inspector.wire.AgentMessage.*
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class WireDecoderTest {
    @Test fun appPresetExcludesFrameworkExtras() {  // misma lista que Filter::appExclude() en C++
        for (p in listOf("org.apache.harmony.", "org.apache.http.", "org.xmlpull.", "org.xml.", "org.w3c.", "gov.nist.", "\$Proxy"))
            assertTrue(p, p in Presets.APP_EXCLUDE)
        assertEquals(20, Presets.APP_EXCLUDE.size)
    }

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private class B {
        val o = ByteArrayOutputStream()
        private fun put(n: Int, f: ByteBuffer.() -> Unit) =
            apply { o.write(ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).also(f).array()) }
        fun u8(v: Int) = put(1) { put(v.toByte()) }
        fun u16(v: Int) = put(2) { putShort(v.toShort()) }
        fun u32(v: Int) = put(4) { putInt(v) }
        fun u64(v: Long) = put(8) { putLong(v) }
        fun f32(v: Float) = put(4) { putFloat(v) }
        fun f64(v: Double) = put(8) { putDouble(v) }
        fun str(s: String) = apply { val b = s.toByteArray(); u32(b.size); o.write(b) }
        fun raw(b: ByteArray) = apply { o.write(b) }
        fun bytes() = o.toByteArray()
    }

    /** EXIT (ts=1,tid=2,depth=3,key=4,flags) con un value arbitrario. */
    private fun exit(flags: Int = 0, v: B.() -> Unit): ByteArray =
        B().apply { u8(4); u64(1); u32(2); u16(3); u64(4); u8(flags); v() }.bytes()

    private fun exitValue(v: B.() -> Unit): WireValue =
        (WireDecoder.decode(exit(0, v)) as Exit).value

    @Test fun goldenEnter() {
        val frame = hex("25000000 03 0100000000000000 02000000 0300 0400000000000000 02 0205000000 0800 02000000 6869")
        assertEquals(
            Enter(1, 2, 3, 4, listOf(WireValue.IntV(5), WireValue.Str("hi", false))),
            WireDecoder.decode(frame.copyOfRange(4, frame.size)),
        )
    }

    @Test fun exitFields() {
        assertEquals(Exit(1, 2, 3, 4, true, WireValue.Void), WireDecoder.decode(exit(1) { u8(0) }))
    }

    @Test fun boxedDepthLimit() {
        fun nested(n: Int): WireValue = exitValue { repeat(n) { u8(11); str("La;") }; u8(0) }
        assertEquals(WireValue.Boxed("La;", WireValue.Void).javaClass, nested(1).javaClass)
        nested(8)
        org.junit.Assert.assertThrows(ProtocolException::class.java) { nested(9) }
    }

    @Test fun allValueTags() {
        assertEquals(WireValue.Void, exitValue { u8(0) })
        assertEquals(WireValue.Null, exitValue { u8(1) })
        assertEquals(WireValue.IntV(-7), exitValue { u8(2); u32(-7) })
        assertEquals(WireValue.LongV(1L shl 40), exitValue { u8(3); u64(1L shl 40) })
        assertEquals(WireValue.FloatV(1.5f), exitValue { u8(4); f32(1.5f) })
        assertEquals(WireValue.DoubleV(2.25), exitValue { u8(5); f64(2.25) })
        assertEquals(WireValue.BoolV(true), exitValue { u8(6); u8(1) })
        assertEquals(WireValue.CharV('Z'), exitValue { u8(7); u16('Z'.code) })
        assertEquals(WireValue.Str("hola", false), exitValue { u8(8); u8(0); str("hola") })
        assertEquals(WireValue.Str("ho", true), exitValue { u8(8); u8(1); str("ho") })
        assertEquals(WireValue.Obj("Lcom/x/Y;", 0xBEEF), exitValue { u8(9); str("Lcom/x/Y;"); u32(0xBEEF) })
        assertEquals(WireValue.Arr("[I", 3, 9), exitValue { u8(10); str("[I"); u32(3); u32(9) })
        assertEquals(
            WireValue.Boxed("Ljava/lang/Integer;", WireValue.IntV(42)),
            exitValue { u8(11); str("Ljava/lang/Integer;"); u8(2); u32(42) },
        )
        assertEquals(WireValue.Unreadable, exitValue { u8(12) })
    }

    @Test fun hello() {
        val b = B().apply { u8(1); u16(1); u32(77); str("com.app"); u8(1) }.bytes()
        assertEquals(Hello(1, 77, "com.app", true), WireDecoder.decode(b))
    }

    @Test fun methodDef() {
        val b = B().apply { u8(2); u64(9); str("Lcom/x/Y;"); str("run"); str("()V") }.bytes()
        assertEquals(MethodDef(9, "Lcom/x/Y;", "run", "()V"), WireDecoder.decode(b))
    }

    @Test fun thread() {
        assertEquals(ThreadName(5, "main"), WireDecoder.decode(B().apply { u8(6); u32(5); str("main") }.bytes()))
    }

    @Test fun dropped() {
        // v1: solo el total (todo es traza).
        assertEquals(Dropped(123, 123, 0), WireDecoder.decode(B().apply { u8(5); u64(123) }.bytes()))
        assertEquals(Dropped(123), WireDecoder.decode(B().apply { u8(5); u64(123) }.bytes()))
        // v2: total, traza, ganchos.
        assertEquals(Dropped(10, 7, 3), WireDecoder.decode(B().apply { u8(5); u64(10); u64(7); u64(3) }.bytes()))
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(B().apply { u8(5); u64(10); u64(7) }.bytes()) }
    }

    @Test fun protocolVersionIs3() {
        assertEquals(3, AgentMessage.PROTOCOL_VERSION)
        val b = B().apply { u8(1); u16(3); u32(77); str("com.app"); u8(0) }.bytes()
        assertEquals(Hello(3, 77, "com.app", false), WireDecoder.decode(b))
    }

    // Misma trama dorada que agent/test/wire_test.cpp "HOOKS_RESULT dorado".
    @Test fun hooksResultGolden() {
        val f = hex("0e000000 09 07000000 00 0200 0040 00 0140 02")
        val m = WireDecoder.decode(f.copyOfRange(4, f.size))
        assertEquals(HooksResult(7, 0, listOf(HookAddResult(0x4000, 0), HookAddResult(0x4001, 2))), m)
        assertEquals(7, (m as Reply).reqId)
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(f.copyOfRange(4, f.size - 1)) }
    }

    // Misma trama dorada que agent/test/wire_test.cpp "NATIVE_LIBS dorado".
    @Test fun nativeLibsGolden() {
        val f = hex("0e000000 0a 0100 03 01000000 61 01000000 62")
        val m = WireDecoder.decode(f.copyOfRange(4, f.size))
        assertEquals(NativeLibs(listOf(NativeLib(3, "a", "b"))), m)
        assertEquals("[native] cronet a", TextFormat.line(m, emptyMap()))
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(f.copyOfRange(4, f.size - 1)) }
    }

    @Test fun unknownKindKeptAsIs() {
        val f = hex("0e000000 0a 0100 63 01000000 61 01000000 62")
        val m = WireDecoder.decode(f.copyOfRange(4, f.size)) as NativeLibs
        assertEquals(99, m.libs.single().kind)
        assertEquals("[native] nativa a", TextFormat.line(m, emptyMap()))
    }

    @Test fun goldenHook() {
        val frame = hex("25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869")
        assertEquals(
            Hook(1, 2, 3, 1, 4, listOf(WireValue.Bytes("hi".toByteArray(), false, 2))),
            WireDecoder.decode(frame.copyOfRange(4, frame.size)),
        )
    }

    @Test fun classListWithAndWithoutAnnotationTail() {
        // 1 clase "La;" super "Lb;", sin interfaces, 1 metodo m()V
        val head = B().apply { u8(0x1D); u32(5); u8(0); u32(1); u32(9); u16(1); str("La;"); str("Lb;"); u16(0); u16(1); str("m"); str("()V") }
        val old = WireDecoder.decode(head.bytes()) as ClassList  // agente sin cola
        assertEquals(emptyList<ClassAnn>(), old.annotations)
        assertEquals("m", old.classes.single().methods.single().name)
        head.apply { u16(1); u16(0); u8(1); str("m()V"); str("@x.Firma(value=X-Sign)") }
        val m = WireDecoder.decode(head.bytes()) as ClassList
        assertEquals(listOf(ClassAnn(0, 1, "m()V", "@x.Firma(value=X-Sign)")), m.annotations)
    }

    @Test fun hookDef() {
        val b = B().apply { u8(7); u16(0xFFFE); str("net"); str("ssl.read") }.bytes()
        assertEquals(HookDef(0xFFFE, "net", "ssl.read"), WireDecoder.decode(b))
    }

    @Test fun bytesTruncatedKeepsOriginalLength() {
        val v = exitValue { u8(13); u8(1); u32(10); u32(4); raw(byteArrayOf(1, 2, 3, 4)) }
        assertEquals(WireValue.Bytes(byteArrayOf(1, 2, 3, 4), true, 10), v)
        v as WireValue.Bytes
        assertTrue(v.truncated)
        assertEquals(10L, v.totalLen)
        assertEquals(4, v.data.size)
        // Igualdad por contenido.
        assertEquals(WireValue.Bytes(byteArrayOf(1, 2), false, 2).hashCode(), WireValue.Bytes(byteArrayOf(1, 2), false, 2).hashCode())
        assertNotEquals(WireValue.Bytes(byteArrayOf(1, 2), false, 2), WireValue.Bytes(byteArrayOf(1, 3), false, 2))
        // n mayor que lo que queda: trama corta.
        assertThrows(ProtocolException::class.java) { exitValue { u8(13); u8(0); u32(5); u32(5); raw(byteArrayOf(1, 2)) } }
        // n mayor que totalLen: inválido.
        assertThrows(ProtocolException::class.java) { exitValue { u8(13); u8(0); u32(1); u32(2); raw(byteArrayOf(1, 2)) } }
        // totalLen es u32 sin signo (el agente lo satura en 0xFFFFFFFF).
        val sat = exitValue { u8(13); u8(1); u32(-1); u32(1); raw(byteArrayOf(7)) } as WireValue.Bytes
        assertEquals(0xFFFFFFFFL, sat.totalLen)
    }

    // Mismas tramas doradas que agent/test/wire_test.cpp y emitter_test.cpp.
    @Test fun goldenHookDefFromCpp() {
        val f = hex("16000000 07 0201 03000000 6e6574 08000000 73736c2e72656164")
        assertEquals(HookDef(0x0102, "net", "ssl.read"), WireDecoder.decode(f.copyOfRange(4, f.size)))
    }

    @Test fun goldenHelloV2FromCpp() {
        val f = hex("0d000000 01 0200 07000000 01000000 70 01")
        assertEquals(Hello(2, 7, "p", true), WireDecoder.decode(f.copyOfRange(4, f.size)))
    }

    @Test fun goldenDroppedV2FromCpp() {
        val f = hex("19000000 05 0500000000000000 0300000000000000 0200000000000000")
        assertEquals(Dropped(5, 3, 2), WireDecoder.decode(f.copyOfRange(4, f.size)))
    }

    @Test fun truncatedThrows() {
        val full = exit(0) { u8(8); u8(0); str("hola") }
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(full.copyOf(full.size - 2)) }
    }

    @Test fun unknownTypeIsSkippableNotFatal() {
        val m = WireDecoder.decode(byteArrayOf(0x7F, 1, 2, 3))
        assertTrue(m is AgentMessage.Unknown)
        m as AgentMessage.Unknown
        assertEquals(0x7F, m.type)
        assertArrayEquals(byteArrayOf(1, 2, 3), m.payload)
        assertEquals(0, (WireDecoder.decode(byteArrayOf(0x40)) as AgentMessage.Unknown).payload.size)
    }

    @Test fun presetMatchesGoldenFile() {
        // Archivo dorado compartido con el test C++ (agent/test/preset_test.cpp). Gradle corre los tests en app/.
        val golden = java.io.File("../agent/test/data/preset.txt").readLines()
            .map { it.trimEnd() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        assertEquals(golden, Presets.APP_EXCLUDE)
    }

    @Test fun commandsFilters() {
        assertArrayEquals(
            hex("0F000000 83 0100 06000000 636f6d2e612e 0000"),
            Commands.filters(listOf("com.a."), listOf()),
        )
    }

    @Test fun commandsSimple() {
        assertArrayEquals(hex("01000000 81"), Commands.start())
        assertArrayEquals(hex("01000000 82"), Commands.stop())
        assertArrayEquals(hex("05000000 84 00010000"), Commands.limits(256))
        assertArrayEquals(hex("09000000 84 00010000 00000100"), Commands.limits(256, 65536))
    }

    @Test fun frameReader() {
        val g = hex("25000000 03 0100000000000000 02000000 0300 0400000000000000 02 0205000000 0800 02000000 6869")
        val r = FrameReader(ByteArrayInputStream(g + Commands.start()))
        assertEquals(0x25, r.next()!!.size)
        assertArrayEquals(byteArrayOf(0x81.toByte()), r.next())
        assertNull(r.next())
    }

    // --- Fase 5: mensajes de memoria. Tramas doradas compartidas con agent/test/memwire_test.cpp. ---
    private fun body(s: String) = hex(s).let { it.copyOfRange(4, it.size) }

    @Test fun replyStatusGolden() {
        val m = WireDecoder.decode(body("18000000 0c 07000000 00 03000000 1000000000000000 02000000 6f6b"))
        assertEquals(ReplyStatus(7, 0, 3, 16, "ok"), m)
    }

    @Test fun replyStatusWithTrailingCursor() {  // cola opcional: u32 = hasta dónde llegó un recorrido recortado (scannedTo)
        val m = WireDecoder.decode(body("1c000000 0c 07000000 05 00000000 1000000000000000 02000000 6f6b a00f0000"))
        assertEquals(ReplyStatus(7, 5, 0, 16, "ok", 4000), m)
    }

    @Test fun agentCapsGolden() {
        assertEquals(AgentCaps(3), WireDecoder.decode(body("05000000 0b 03000000")))
    }

    @Test fun heapObjectGolden() {
        val m = WireDecoder.decode(body("39000000 0e 02000000 0500000000000000 03000000 4c613b 09000000 1000000000000000 ffffffff 00000000 0100 01000000 78 01000000 49 02 07000000"))
        assertEquals(HeapObject(2, 5, "La;", 9, 16, null, 0, listOf(HeapField("x", "I", WireValue.IntV(7)))), m)
    }

    @Test fun heapObjectWithFieldOwnersTail() {
        val m = WireDecoder.decode(body("00000000 0e 02000000 0500000000000000 03000000 4c613b 09000000 1000000000000000 ffffffff 00000000 0100 01000000 78 01000000 49 02 07000000 0100 03000000 4c623b 0000")) as HeapObject
        assertEquals(HeapField("x", "I", WireValue.IntV(7), owner = "Lb;"), m.fields.single())
    }

    @Test fun heapObjectWithoutOwnersTailHasNullOwner() {
        val m = WireDecoder.decode(body("39000000 0e 02000000 0500000000000000 03000000 4c613b 09000000 1000000000000000 ffffffff 00000000 0100 01000000 78 01000000 49 02 07000000")) as HeapObject
        assertNull(m.fields.single().owner)
    }

    @Test fun staticsViewGolden() {
        val m = WireDecoder.decode(body("54000000 0e 05000000 0300000000000040 03000000 4c613b 09000000 0700000000000000 feffffff 00000000 0100 04000000 4d4f444f 12000000 4c6a6176612f6c616e672f537472696e673b 08 00 06000000 707275656261")) as HeapObject
        assertTrue(m.statics); assertNull(m.arrayLen)
        assertEquals((1L shl 62) or 3, m.handle); assertEquals(7L, m.size)
        assertEquals(HeapField("MODO", "Ljava/lang/String;", WireValue.Str("prueba", false)), m.fields.single())
    }

    @Test fun allocStatsGolden() {
        val m = WireDecoder.decode(body("79000000 10 03000000 00 0100000000000000 40000000 0200000000000000 0300000000000000 0400000000000000 0000000000000000 0100 03000000 4c613b 0500000000000000 0600000000000000 0100 03000000 4c613b 0500000000000000 0600000000000000 01 03000000 4c613b 01000000 6d 07000000 09000000"))
        assertEquals(
            AllocStats(3, 0, 1, 64, 2, 3, 4, 0, listOf(HistoRow("La;", 5, 6)),
                listOf(AllocSite("La;", 5, 6, listOf(AllocFrame("La;", "m", 7, 9))))),
            m,
        )
    }

    @Test fun heapHistoRoundTrip() {
        val b = B().u8(0x0d).u32(9).u64(5).u64(100).u64(2000).u16(2).str("La;").u64(1).u64(2).str("Lb;").u64(3).u64(4)
        assertEquals(
            HeapHistoResult(9, 5, 100, 2000, listOf(HistoRow("La;", 1, 2), HistoRow("Lb;", 3, 4))),
            WireDecoder.decode(b.bytes()),
        )
    }

    @Test fun heapRefsRoundTrip() {
        val b = B().u8(0x0f).u32(4).u8(0).u16(2).u8(0).u64(11).str("La;").u32(7).str("campo").u8(6).u64(0).str("").u32(0).str("")
        assertEquals(
            HeapRefs(4, 0, listOf(HeapRef(0, 11, "La;", 7, "campo"), HeapRef(6, 0, "", 0, ""))),
            WireDecoder.decode(b.bytes()),
        )
    }

    @Test fun modifiedUtf8FromJni() {  // GetStringUTFRegion: NUL = C0 80, emoji = dos sustitutos de 3 bytes
        val b = B().u8(0x0c).u32(1).u8(0).u32(0).u64(0).u32(10).raw(hex("61 c0 80 ed a0 bd ed b8 80 62"))
        val emoji = String(Character.toChars(0x1F600))
        assertEquals("a\u0000" + emoji + "b", (WireDecoder.decode(b.bytes()) as ReplyStatus).message)
        val std = B().u8(0x0c).u32(1).u8(0).u32(0).u64(0).u32(4).raw(hex("f0 9f 98 80"))   // UTF-8 estándar
        assertEquals(emoji, (WireDecoder.decode(std.bytes()) as ReplyStatus).message)
    }

    @Test fun invalidArrayLenAndHostileListsAreRejected() {
        assertThrows(ProtocolException::class.java) {
            WireDecoder.decode(B().u8(0x0e).u32(1).u64(1).str("La;").u32(0).u64(0).u32(-5).u32(0).u16(0).bytes())
        }
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(B().u8(0x0d).u32(1).u64(0).u64(0).u64(0).u16(65535).bytes()) }
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(B().u8(0x0c).u32(1).u8(0).u32(0).u64(0).u32(-1).bytes()) }
    }

    @Test fun messageSizeCoversNewTypes() {
        val msgs = listOf(
            AgentCaps(1), ReplyStatus(1, 0, 0, 0, "ok"), HeapHistoResult(1, 0, 0, 0, listOf(HistoRow("La;", 1, 1))),
            HeapObject(1, 1, "La;", 1, 1, null, 0, listOf(HeapField("x", "I", WireValue.IntV(1)))),
            HeapRefs(1, 0, listOf(HeapRef(0, 1, "La;", 1, "x"))),
            AllocStats(1, 0, 1, 1, 1, 1, 1, 0, listOf(HistoRow("La;", 1, 1)), listOf(AllocSite("La;", 1, 1, listOf(AllocFrame("La;", "m", 1))))),
        )
        for (m in msgs) assertTrue(m.toString(), MessageSize.of(m) > 0)
        assertTrue(MessageSize.of(msgs[3]) > MessageSize.of(msgs[0]))
    }

    @Test fun mutf8RejectsOverlongAndLoneSurrogates() {
        fun msg(h: String) = (WireDecoder.decode(B().u8(0x0c).u32(1).u8(0).u32(0).u64(0).u32(hex(h).size).raw(hex(h)).bytes()) as ReplyStatus).message
        val fffd = "\uFFFD"
        assertEquals(fffd + fffd, msg("c1 81").let { if (it.length == 2) it else "x" })   // C1 81 sobrelargo (dos bytes inválidos)
        assertEquals("\u0000", msg("c0 80"))                                          // NUL de JNI sigue válido
        assertTrue(msg("c0 81").all { it == '\uFFFD' })                               // otro C0 es sobrelargo
        assertEquals(fffd, msg("e0 80 80"))                                           // 3 bytes que codifican 0: sobrelargo
        assertEquals(fffd, msg("ed a0 bd"))                                           // sustituto alto suelto
        assertEquals(fffd, msg("ed b8 80"))                                           // sustituto bajo suelto
    }

    // Intervención (fase 7): los mismos bytes que agent/test/ivwire_test.cpp.
    @Test fun ivEventGolden() {
        val m = WireDecoder.decode(hex("14 0100000000000000 02000000 03 0400 0500000000000000 02000000 6f6b"))
        assertEquals(IvEvent(1, 2, 3, 4, 5, "ok"), m)
    }

    private fun B.local(name: String, sig: String, slot: Int, handle: Long, v: B.() -> Unit) { str(name); str(sig); u16(slot); u64(handle); v() }

    private val expectedLocals = listOf(
        IvLocal("n", "I", 1, 0, WireValue.IntV(7)),
        IvLocal("s", "Ljava/lang/String;", 2, 0, WireValue.Str("hi", false)),
        IvLocal("o", "La;", 3, 99, WireValue.Obj("La;", 5)),
    )
    private fun B.threeLocals() {
        u16(3)
        local("n", "I", 1, 0) { u8(2); u32(7) }
        local("s", "Ljava/lang/String;", 2, 0) { u8(8); u8(0); str("hi") }
        local("o", "La;", 3, 99) { u8(9); str("La;"); u32(5) }
    }

    @Test fun ivParkedRoundTrip() {
        val bytes = B().apply {
            u8(0x11); u32(1); u16(2); u8(0); u64(3); u32(4); u32(5000); u64(6)
            u16(2)
            str("La;"); str("m"); str("()V"); u64(10); u32(-1)
            str("Lb;"); str("n"); str("(I)I"); u64(11); u32(42)
            threeLocals()
        }.bytes()
        val m = WireDecoder.decode(bytes) as IvParked
        assertEquals(IvParked(1, 2, 0, 3, 4, 5000, 6, listOf(IvFrameInfo("La;", "m", "()V", 10, -1), IvFrameInfo("Lb;", "n", "(I)I", 11, 42)), expectedLocals), m)
        for (k in 1 until bytes.size) assertThrows(ProtocolException::class.java) { WireDecoder.decode(bytes.copyOf(k)) }  // cualquier corte
    }

    @Test fun ivResumedRoundTrip() {
        assertEquals(IvResumed(9, 1, 2), WireDecoder.decode(hex("12 09000000 01 0200000000000000")))
    }

    @Test fun ivFrameIsReply() {
        val m = WireDecoder.decode(B().apply { u8(0x13); u32(7); u32(1); u16(2); threeLocals() }.bytes())
        assertTrue(m is AgentMessage.Reply)
        assertEquals(IvFrame(7, 1, 2, expectedLocals), m)
        assertEquals(7, (m as AgentMessage.Reply).reqId)
    }

    // API (fase 9): las mismas tramas que agent/test/apiwire_test.cpp.
    private val callResultHex = "16 03000000 00 0100000000000000 0000000000000000 02 05000000 00000000 00000000"
    private val methodsHex = "17 02000000 00 0100 03000000 4c613b 01000000 73 05000000 2849492949 09000000"

    @Test fun callResultGolden() {
        assertEquals(CallResult(3, 0, 1, 0, WireValue.IntV(5), "", ""), WireDecoder.decode(hex(callResultHex)))
    }

    @Test fun methodsGolden() {
        assertEquals(Methods(2, 0, listOf(MethodInfo("La;", "s", "(II)I", 9))), WireDecoder.decode(hex(methodsHex)))
    }

    @Test fun nativeHits() {
        val h = WireDecoder.decode(B().u8(0x1A).u32(7).u8(1).u64(4096).u16(1).u64(0x7000).u8(2).u8(4).raw(byteArrayOf(1, 2, 3, 4)).bytes()) as AgentMessage.NativeHits
        assertEquals(7, h.reqId); assertEquals(true, h.truncated); assertEquals(4096L, h.scanned)
        assertEquals(0x7000L, h.hits[0].address); assertEquals(2, h.hits[0].patOff); assertArrayEquals(byteArrayOf(1, 2, 3, 4), h.hits[0].ctx)
    }

    @Test fun dexHits() {
        val none = WireDecoder.decode(B().u8(0x1E).u32(7).u8(0).u64(4096).u64(0x9000).u16(0).bytes()) as AgentMessage.DexHits
        assertEquals(7, none.reqId); assertFalse(none.truncated); assertEquals(4096L, none.scanned); assertEquals(0x9000L, none.nextFrom); assertTrue(none.hits.isEmpty())
        val two = WireDecoder.decode(B().u8(0x1E).u32(7).u8(1).u64(1).u64(0x500).u16(2)
            .u64(0x1000).u32(5000).u8(35).u8(3).str("[anon:dalvik-DEX data]").u64(0x8000).u32(70000).u8(39).u8(0).str("").bytes()) as AgentMessage.DexHits
        assertTrue(two.truncated); assertEquals(2, two.hits.size)
        assertEquals(DexHit(0x1000, 5000, 35, 3, "[anon:dalvik-DEX data]"), two.hits[0])
        assertEquals(DexHit(0x8000, 70000, 39, 0, ""), two.hits[1])
    }

    @Test fun nativeHitsScannedToTail() {
        val h = WireDecoder.decode(B().u8(0x1A).u32(7).u8(1).u64(4096).u16(0).u64(0x7123).bytes()) as AgentMessage.NativeHits
        assertEquals(0x7123L, h.scannedTo)
        assertEquals(0L, (WireDecoder.decode(B().u8(0x1A).u32(7).u8(0).u64(1).u16(0).bytes()) as AgentMessage.NativeHits).scannedTo)  // agente viejo: sin cola
    }

    @Test fun nativeModulesAndBytes() {
        val m = B().u8(0x18).u32(5).u16(1).str("libx.so").str("/data/app/x/lib/arm64/libx.so").u64(0x7000).u64(0x2000)
        assertEquals(Modules(5, listOf(NativeModule("libx.so", "/data/app/x/lib/arm64/libx.so", 0x7000, 0x2000))), WireDecoder.decode(m.bytes()))
        val d = WireDecoder.decode(B().u8(0x19).u32(6).u64(0x7000).u32(2).raw(byteArrayOf(1, -2)).bytes()) as NativeBytes
        assertEquals(6, d.reqId); assertEquals(0x7000L, d.address); assertArrayEquals(byteArrayOf(1, -2), d.data)
        assertThrows(ProtocolException::class.java) { WireDecoder.decode(B().u8(0x19).u32(6).u64(0x7000).u32(9).raw(byteArrayOf(1)).bytes()) }
    }

    @Test fun nativeHookListGolden() {
        val m = B().u8(0x1B).u32(7).u16(2)
            .u16(0).u64(0x7f1000).str("libcrypto.so+0x1234").str("x0:32").u64(5)
            .u16(3).u64(0x7f2000).str("libfoo.so+0x10").str("x0:0,x1:16").u64(0)
        assertEquals(
            NativeHookList(7, listOf(
                NativeHook(0, 0x7f1000, "libcrypto.so+0x1234", "x0:32", 5),
                NativeHook(3, 0x7f2000, "libfoo.so+0x10", "x0:0,x1:16", 0),
            )),
            WireDecoder.decode(m.bytes()),
        )
    }

    @Test fun callResultWithException() {
        val b = B().u8(0x16).u32(4).u8(11).u64(7).u64(0).u8(0).str("Ljava/lang/IllegalStateException;").str("fx-call-boom")
        assertEquals(
            CallResult(4, 11, 7, 0, WireValue.Void, "Ljava/lang/IllegalStateException;", "fx-call-boom"),
            WireDecoder.decode(b.o.toByteArray()),
        )
    }

    @Test fun apiMessagesCutAtEveryByteAreProtocolErrors() {
        for (h in listOf(callResultHex, methodsHex)) {
            val full = hex(h)
            for (n in 1 until full.size) assertThrows(ProtocolException::class.java) { WireDecoder.decode(full.copyOf(n)) }
        }
    }
}
