package com.lordmacu.inspector.wire

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Misma trama dorada que agent/test/server_test.cpp "HOOKS_ADD dorado".
    @Test fun hooksAddGolden() {
        assertArrayEquals(hex("0c000000 85 01000000 0100 01000000 61"), Commands.hooksAdd(1, listOf("a")))
    }

    @Test fun hooksAddCapsFrameAt64KiB() {
        // len = 1 (tipo) + 4 (reqId) + 2 (n) + 4 + largo de la línea.
        val fits = "x".repeat(Commands.MAX_COMMAND_BYTES - 11)
        assertEquals(4 + Commands.MAX_COMMAND_BYTES, Commands.hooksAdd(1, listOf(fits)).size)
        val e = assertThrows(IllegalArgumentException::class.java) { Commands.hooksAdd(1, listOf(fits + "x")) }
        assertTrue(e.message!!, e.message!!.contains("hasta 65536"))
    }

    @Test fun hooksAddRejectsReqIdZero() {
        assertThrows(IllegalArgumentException::class.java) { Commands.hooksAdd(0, listOf("a")) }
    }

    // --- Fase 5: comandos de memoria (mismas tramas que agent/test/memwire_test.cpp) ---
    @Test fun heapFindGolden() {
        assertArrayEquals(hex("15000000 87 01000000 03000000 4c613b c8000000 03 2a000000"), Commands.heapFind(1, "La;", 200, true, 42))
    }

    @Test fun heapFindTextGolden() {
        assertArrayEquals(
            hex("1a000000 87 04000000 00000000 64000000 04 00000000 07 01 02000000 6678"),
            Commands.heapFindText(4, "fx".toByteArray(), 7, 1, 100),
        )
        // after (reanudar el recorrido) viaja en el campo hash, antes sin uso con la bandera 4
        assertArrayEquals(
            hex("1a000000 87 04000000 00000000 64000000 04 e8030000 07 01 02000000 6678"),
            Commands.heapFindText(4, "fx".toByteArray(), 7, 1, 100, after = 1000),
        )
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFindText(4, ByteArray(0), 7, 1, 100) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFindText(4, ByteArray(257), 7, 1, 100) }
    }

    @Test fun heapFindClassesSetsFlag8() {
        assertArrayEquals(hex("15000000 87 02000000 03000000 4c613b 00000000 08 00000000"), Commands.heapFindClasses(2, "La;"))
    }

    @Test fun objOpenSelfUsesFFFFFFFF() {
        assertArrayEquals(hex("15000000 88 01000000 0500000000000000 ffffffff 00000000"), Commands.objOpen(1, 5, null))
        assertArrayEquals(hex("15000000 88 01000000 0500000000000000 02000000 03000000"), Commands.objOpen(1, 5, 2, 3))
    }

    @Test fun otherMemoryCommands() {
        assertArrayEquals(hex("07000000 86 01000000 0a00"), Commands.heapHisto(1, 10))
        assertArrayEquals(hex("0f000000 89 01000000 0500000000000000 1400"), Commands.objReferrers(1, 5, 20))
        assertArrayEquals(hex("0d000000 8a 01000000 40000000 e8030000"), Commands.allocStart(1, 64, 1000))
        assertArrayEquals(hex("05000000 8b 01000000"), Commands.allocStop(1))
    }

    @Test fun pinCommand() {
        assertArrayEquals(hex("0e000000 a2 01000000 01 0500000000000000"), Commands.pin(1, 1, 5))
        assertArrayEquals(hex("0e000000 a2 01000000 03 0000000000000000"), Commands.pin(1, 3, 0))
        assertThrows(IllegalArgumentException::class.java) { Commands.pin(1, 4, 5) }
    }

    @Test fun nativeCommands() {
        assertArrayEquals(hex("05000000 99 01000000"), Commands.modules(1))
        assertArrayEquals(hex("11000000 9a 01000000 3412000000000000 10000000"), Commands.nativeRead(1, 0x1234, 16))
        assertThrows(IllegalArgumentException::class.java) { Commands.nativeRead(1, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { Commands.nativeRead(1, 0, 65537) }
        assertArrayEquals(hex("12000000 9b 01000000 0500 03000000 6c6962 0200 aabb"), Commands.nativeFind(1, byteArrayOf(0xAA.toByte(), 0xBB.toByte()), "lib", 5))
        assertArrayEquals(hex("2a000000 9b 01000000 0500 03000000 6c6962 0200 aabb 0010000000000000 0020000000000000 0018000000000000"),
            Commands.nativeFind(1, byteArrayOf(0xAA.toByte(), 0xBB.toByte()), "lib", 5, from = 0x1000, to = 0x2000, after = 0x1800))  // cola opcional from,to,after
        assertThrows(IllegalArgumentException::class.java) { Commands.nativeFind(1, ByteArray(0), null, 5) }
        assertArrayEquals(hex("18000000 a5 01000000 0500 01 0010000000000000 0020000000000000"), Commands.dexScan(1, 5, true, 0x1000, 0x2000))
        assertArrayEquals(hex("18000000 a5 01000000 4000 00 0000000000000000 0000000000000000"), Commands.dexScan(1, 64, false, 0, 0))
        assertThrows(IllegalArgumentException::class.java) { Commands.dexScan(1, 0, false, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { Commands.dexScan(1, 65, false, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { Commands.modules(0) }
    }

    @Test fun classesGolden() {
        // reqId 1, mode 1 (retorno), inApp, from 0, limit 200, query "[B"
        assertArrayEquals(hex("13000000 a4 01000000 01 01 00000000 c800 02000000 5b42"), Commands.classes(1, 1, "[B", true, 0, 200))
        assertArrayEquals(hex("13000000 a4 01000000 02 01 00000000 c800 02000000 5b42"), Commands.classes(1, 2, "[B", true, 0, 200))  // modo asignable
        assertArrayEquals(hex("13000000 a4 01000000 03 01 00000000 c800 02000000 5b42"), Commands.classes(1, 3, "[B", true, 0, 200))  // modo declara
        assertArrayEquals(hex("13000000 a4 01000000 04 01 00000000 c800 02000000 5b42"), Commands.classes(1, 4, "[B", true, 0, 200))  // modo anotado
        assertArrayEquals(hex("13000000 a4 01000000 05 01 00000000 c800 02000000 5b42"), Commands.classes(1, 5, "[B", true, 0, 200))  // modo 5: todas las clases inApp
        assertArrayEquals(hex("13000000 a4 01000000 06 01 00000000 c800 02000000 5b42"), Commands.classes(1, 6, "[B", true, 0, 200))  // modo 6: nameContains
        assertThrows(IllegalArgumentException::class.java) { Commands.classes(1, 7, "x", false, 0, 200) }  // mode fuera de rango
        assertThrows(IllegalArgumentException::class.java) { Commands.classes(1, 0, "x", false, 0, 600) }  // limit fuera de rango
    }

    @Test fun stateWatchGolden() {
        assertArrayEquals(hex("170000009f010000000003000000" + "4c613b" + "0100000078" + "00000000" + "01"), Commands.stateWatch(1, "La;", "x", "", true))
    }

    @Test fun stateFrameworksGolden() {
        assertArrayEquals(hex("06000000a10300000001"), Commands.stateFrameworks(3, true))
        assertArrayEquals(hex("06000000a10300000000"), Commands.stateFrameworks(3, false))
    }

    @Test fun stateUnwatchGolden() {
        assertArrayEquals(hex("07000000a0020000000070"), Commands.stateUnwatch(2, 0x7000))
    }

    @Test fun nativeHookCommands() {
        // SET: u32 reqId, str modulo, str loc, u16 maxHits, str dumpSpec
        assertArrayEquals(
            hex("20000000 9c 01000000 04000000 6c696263 04000000 30783130 0100 05000000 78303a3332"),
            Commands.nativeHookSet(1, "libc", "0x10", 1, "x0:32"),
        )
        // hw=true añade un u8 final; hw=false conserva el frame viejo
        assertArrayEquals(
            hex("21000000 9c 01000000 04000000 6c696263 04000000 30783130 0100 05000000 78303a3332 01"),
            Commands.nativeHookSet(1, "libc", "0x10", 1, "x0:32", hw = true),
        )
        assertArrayEquals(Commands.nativeHookSet(1, "libc", "0x10", 1, "x0:32"), Commands.nativeHookSet(1, "libc", "0x10", 1, "x0:32", hw = false))
        // all=true añade un 2º u8 (tras el de hw): all sin hw manda hw=0 delante
        assertArrayEquals(
            hex("22000000 9c 01000000 04000000 6c696263 04000000 30783130 0100 05000000 78303a3332 00 01"),
            Commands.nativeHookSet(1, "libc", "0x10", 1, "x0:32", all = true),
        )
        assertArrayEquals(
            hex("22000000 9c 01000000 04000000 6c696263 04000000 30783130 0100 05000000 78303a3332 01 01"),
            Commands.nativeHookSet(1, "libc", "0x10", 1, "x0:32", hw = true, all = true),
        )
        assertArrayEquals(hex("07000000 9d 01000000 ffff"), Commands.nativeHookClear(1, 0xFFFF))
        assertArrayEquals(hex("07000000 9d 01000000 0300"), Commands.nativeHookClear(1, 3))
        assertArrayEquals(hex("05000000 9e 01000000"), Commands.nativeHookList(1))
        assertThrows(IllegalArgumentException::class.java) { Commands.nativeHookSet(1, "libc", "0x10", 0, "") }
        assertThrows(IllegalArgumentException::class.java) { Commands.nativeHookClear(1, 0x10000) }
        assertThrows(IllegalArgumentException::class.java) { Commands.nativeHookList(0) }
    }

    @Test fun reqIdZeroRejected() {
        val all = listOf<() -> Any>(
            { Commands.heapHisto(0, 1) }, { Commands.heapFind(0, "La;", 1, false, null) }, { Commands.heapFindClasses(0, "La;") },
            { Commands.heapFindText(0, byteArrayOf(1), 1, 1, 1) }, { Commands.objOpen(0, 1, null) },
            { Commands.objReferrers(0, 1, 1) }, { Commands.allocStart(0, 1, 1) }, { Commands.allocStop(0) },
        )
        for (f in all) assertThrows(IllegalArgumentException::class.java) { f() }
    }

    @Test fun memoryCommandRangesAreValidated() {
        assertThrows(IllegalArgumentException::class.java) { Commands.heapHisto(1, 0x10000) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapHisto(1, -1) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFindText(1, byteArrayOf(1), 0, 1, 1) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFindText(1, byteArrayOf(1), 8, 1, 1) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFindText(1, byteArrayOf(1), 1, 4, 1) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFind(1, "La;", -1, false, null) }
        assertThrows(IllegalArgumentException::class.java) { Commands.objReferrers(1, 5, 0x10000) }
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFind(1, "L" + "a".repeat(Commands.MAX_COMMAND_BYTES), 1, false, null) }
    }

    @Test fun classSigAndAllocLimits() {
        Commands.heapFind(1, "L" + "a".repeat(4095), 1, false, null) // 4096 bytes: cabe
        assertThrows(IllegalArgumentException::class.java) { Commands.heapFind(1, "L" + "a".repeat(4096), 1, false, null) }
        assertThrows(IllegalArgumentException::class.java) { Commands.allocStart(1, 0, 10) }
        assertThrows(IllegalArgumentException::class.java) { Commands.allocStart(1, 1, -1) }
    }

    // Intervención (fase 7): los mismos bytes que agent/test/ivwire_test.cpp.
    @Test fun ivRuleSetGolden() {
        assertArrayEquals(
            hex("26000000 91 01000000 0200 03000000 4c613b 01000000 6d 03000000 282949 00 00 01 63000000 00000000 00"),
            Commands.ivRuleSet(1, 2, "La;", "m", "()I", 0, 0, InputValue.I(99), "", 0),
        )
    }

    @Test fun ivResumeHoldIsMode4() {
        assertArrayEquals(hex("0a000000 8e 07000000 03000000 04"), Commands.ivResume(7, 3, 4))
    }

    @Test fun ivResumeAllUsesFFFFFFFF() {
        assertArrayEquals(hex("0a000000 8e 07000000 ffffffff 00"), Commands.ivResume(7, -1, 0))
    }

    @Test fun ivNetRuleSetCarriesBody() {
        assertArrayEquals(hex("1c000000 93 01000000 0200 03000000 474554 03000000 2a2f63 01 02000000 6162"),
            Commands.ivNetRuleSet(1, 2, "GET", "*/c", 1, byteArrayOf(0x61, 0x62)))
        val big = Commands.ivNetRuleSet(1, 2, "GET", "*/c", 0, ByteArray(4 * 1024 * 1024))
        assertTrue(big.size - 4 <= Commands.MAX_NET_RULE_COMMAND_BYTES)
        assertThrows(IllegalArgumentException::class.java) { Commands.ivNetRuleSet(1, 2, "GET", "*/c", 0, ByteArray(4 * 1024 * 1024 + 1)) }
        assertThrows(IllegalArgumentException::class.java) { Commands.ivNetRuleSet(1, 2, "GET", "a".repeat(513), 0, ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { Commands.ivNetRuleSet(1, 2, "A".repeat(17), "*", 0, ByteArray(0)) }
    }

    @Test fun ivOtherCommandsGoldenAndRanges() {
        assertArrayEquals(hex("07000000 8d 01000000 0200"), Commands.ivBpClear(1, 2))
        assertArrayEquals(hex("0b000000 8f 01000000 02000000 0300"), Commands.ivInspect(1, 2, 3))
        assertArrayEquals(hex("05000000 95 01000000"), Commands.ivClearAll(1))
        // Sin acción (G3): el cuerpo termina con `hasAction=0` (00). Back-compat: el agente lee el sufijo solo si llegó.
        assertArrayEquals(
            hex("2f000000 8c 01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31 00"),
            Commands.ivBpSet(1, 2, "La;", "m", "()V", -1, 1, 5000, "arg0==1"),
        )
        assertThrows(IllegalArgumentException::class.java) { Commands.ivClearAll(0) }
        assertThrows(IllegalArgumentException::class.java) { Commands.ivResume(1, 1, 5) }
        assertThrows(IllegalArgumentException::class.java) { Commands.ivBpSet(1, 1, "La;", "m", "()V", -1, 4, 0, "") }
        assertThrows(IllegalArgumentException::class.java) { Commands.ivBpSet(1, 1, "La;", "m", "()V", -1, 0, 0, "x".repeat(70000)) }
        assertArrayEquals(hex("12000000 90 01000000 02000000 0300 0400 01 05000000"), Commands.ivSetLocal(1, 2, 3, 4, InputValue.I(5)))
        // force-return (G2): len | 0x96 | reqId | parkId | value(bool true = 05 01)
        assertArrayEquals(hex("0b000000 96 01000000 07000000 0501"), Commands.ivForceReturn(1, 7, InputValue.Z(true)))
    }

    @Test fun ivBpSetWithActionGolden() {
        // force-return (G3): sufijo hasAction=1, tipo=1, value(bool true = 05 01)
        assertArrayEquals(
            hex("32000000 8c 01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31 01 01 0501"),
            Commands.ivBpSet(1, 2, "La;", "m", "()V", -1, 1, 5000, "arg0==1", com.lordmacu.inspector.intervene.BpAction.ForceReturn(InputValue.Z(true))),
        )
        // set-local (G3): sufijo hasAction=1, tipo=0, depth=0 (0000), slot=3 (0300), value(int 1 = 01 01000000)
        assertArrayEquals(
            hex("39000000 8c 01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31 01 00 0000 0300 01 01000000"),
            Commands.ivBpSet(1, 2, "La;", "m", "()V", -1, 1, 5000, "arg0==1", com.lordmacu.inspector.intervene.BpAction.SetLocal(0, 3, InputValue.I(1))),
        )
    }

    @Test fun noCommandOpcodeCollides() {
        val frames = listOf(
            Commands.start(), Commands.stop(), Commands.filters(emptyList(), emptyList()), Commands.limits(1), Commands.hooksAdd(1, emptyList()),
            Commands.heapHisto(1, 1), Commands.heapFind(1, "La;", 1, false, null), Commands.objOpen(1, 1, null), Commands.objReferrers(1, 1, 1),
            Commands.allocStart(1, 1, 1), Commands.allocStop(1),
            Commands.ivBpSet(1, 1, "a", "b", "c", -1, 0, 0, ""), Commands.ivBpClear(1, 1), Commands.ivResume(1, 1, 0), Commands.ivInspect(1, 1, 0),
            Commands.ivSetLocal(1, 1, 0, 0, InputValue.Null), Commands.ivRuleSet(1, 1, "a", "b", "c", 0, 0, InputValue.Null, "", 0),
            Commands.ivRuleClear(1, 1), Commands.ivNetRuleSet(1, 1, "GET", "*", 0, ByteArray(0)), Commands.ivNetRuleClear(1, 1), Commands.ivClearAll(1),
            Commands.ivForceReturn(1, 1, InputValue.Null),
            Commands.call(1, false, true, "La;", "m", "()V", 0, 0, emptyList()), Commands.classMethods(1, "La;", false),
        ).map { it[4].toInt() and 0xFF }
        assertEquals(frames.size, frames.toSet().size)
        assertEquals((0x8C..0x95).toList(), frames.filter { it in 0x8C..0x95 })
        assertEquals(listOf(0x96, 0x97, 0x98), frames.filter { it >= 0x96 && it !in 0x8C..0x95 })  // 0x96 = force-return (fase 7); fase 9 usa 0x97-0x98
    }

    @Test fun callGolden() {
        assertArrayEquals(
            hex("32000000 97 03000000 02 03000000 4c613b 01000000 73 05000000 2849492949 0000000000000000 00000000 02 01 02000000 01 03000000"),
            Commands.call(3, false, true, "La;", "s", "(II)I", 0, 0, listOf(InputValue.I(2), InputValue.I(3))),
        )
        assertArrayEquals(hex("0d000000 98 02000000 03000000 4c613b 01"), Commands.classMethods(2, "La;", true))
    }

    @Test fun timeoutCappedAt60000() {
        val f = Commands.call(1, true, false, "La;", "m", "()V", 9, 1_000_000, emptyList())
        // len(4) tipo(1) reqId(4) flags(1) 3 cadenas(7+5+7) handle(8) timeout(4)
        val off = 4 + 1 + 4 + 1 + 7 + 5 + 7 + 8
        assertEquals(60000, java.nio.ByteBuffer.wrap(f, off, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(1, f[9].toInt())  // onMain
        val neg = Commands.call(1, false, false, "La;", "m", "()V", 0, -5, emptyList())
        assertEquals(0, java.nio.ByteBuffer.wrap(neg, off, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
    }

    @Test fun observeSetsFlagBit16() {
        assertEquals(16, Commands.call(1, false, false, "La;", "m", "()V", 0, 0, emptyList(), observe = true)[9].toInt())
        assertEquals(16 or 1 or 8, Commands.call(1, true, false, "La;", "m", "()V", 0, 0, emptyList(), pin = true, observe = true)[9].toInt())
        assertEquals(0, Commands.call(1, false, false, "La;", "m", "()V", 0, 0, emptyList())[9].toInt())
    }

    @Test fun apiCommandsRejectBadInput() {
        assertThrows(IllegalArgumentException::class.java) { Commands.call(0, false, false, "La;", "m", "()V", 0, 0, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { Commands.call(1, false, false, "La;", "m", "()V", 0, 0, List(33) { InputValue.Null }) }
        assertThrows(IllegalArgumentException::class.java) { Commands.call(1, false, false, "L" + "a".repeat(4096), "m", "()V", 0, 0, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { Commands.classMethods(0, "La;", false) }
        assertThrows(IllegalArgumentException::class.java) { Commands.classMethods(1, "a".repeat(4097), false) }
    }

    @Test fun stateWatchNativeGolden() {
        assertArrayEquals(hex("21000000 9f 01000000 01 07000000 6c6962782e736f 1000000000000000 04000000 00000000"),
            Commands.stateWatchNative(1, "libx.so", 0x10, 4, true, 0))
        assertArrayEquals(hex("1a000000 9f 02000000 02 00000000 00100000f7ffffff 40000000 64000000"),
            Commands.stateWatchNative(2, "", -0x8FFFFF000L, 64, false, 100))
    }
}
