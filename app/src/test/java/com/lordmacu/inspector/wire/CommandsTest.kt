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
}
