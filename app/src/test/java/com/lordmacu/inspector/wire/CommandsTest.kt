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
}
