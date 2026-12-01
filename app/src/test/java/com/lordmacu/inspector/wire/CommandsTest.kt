package com.lordmacu.inspector.wire

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CommandsTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Misma trama dorada que agent/test/server_test.cpp "HOOKS_ADD dorado".
    @Test fun hooksAddGolden() {
        assertArrayEquals(hex("0c000000 85 01000000 0100 01000000 61"), Commands.hooksAdd(1, listOf("a")))
    }

    @Test fun hooksAddRejectsReqIdZero() {
        assertThrows(IllegalArgumentException::class.java) { Commands.hooksAdd(0, listOf("a")) }
    }
}
