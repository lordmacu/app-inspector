package com.lordmacu.inspector.query

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueryProtocolTest {
    @Test fun parsesScreenUiMappingLaunch() {
        assertEquals(QueryRequest.Screen("com.x"), QueryProtocol.parse("screen com.x"))
        assertEquals(QueryRequest.Ui("com.x"), QueryProtocol.parse("ui com.x"))
        assertEquals(QueryRequest.MappingPut("com.x", "1.0", 10), QueryProtocol.parse("mapping com.x 1.0 10"))
        assertEquals(QueryRequest.Launch("com.x", true), QueryProtocol.parse("launch com.x 1"))
        assertNull(QueryProtocol.parse("sh -c ls"))
        assertNull(QueryProtocol.parse("screen"))
    }

    @Test fun versionIsPercentDecoded() {
        assertEquals(QueryRequest.MappingPut("com.x", "1.0+12 beta", 5), QueryProtocol.parse("mapping com.x 1.0%2B12%20beta 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%2 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%-1 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%+1 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%0A 5"))
    }

    @Test fun invalidPackageRejected() {
        assertNull(QueryProtocol.parse("screen ../etc"))
        assertNull(QueryProtocol.parse("ui com.x;reboot"))
        assertNull(QueryProtocol.parse("mapping com.x ../v 10"))
    }

    @Test fun mappingOver200MiBRejected() {
        assertNull(QueryProtocol.parse("mapping com.x 1 ${(200L shl 20) + 1}"))
        assertNull(QueryProtocol.parse("mapping com.x 1 0"))
        assertEquals(QueryRequest.MappingPut("com.x", "1", 200L shl 20), QueryProtocol.parse("mapping com.x 1 ${200L shl 20}"))
    }

    @Test fun sessionsParses() {
        assertEquals(QueryRequest.Sessions("com.x"), QueryProtocol.parse("sessions com.x"))
        assertNull(QueryProtocol.parse("sessions ../x"))
        assertNull(QueryProtocol.parse("import com.x 10"))
    }

    @Test fun okFrameHasExactLength() {
        val json = "{\"a\":\"ñ\"}".toByteArray()
        assertArrayEquals("ok ${json.size}\n".toByteArray() + json, QueryProtocol.ok(json))
        assertEquals("err uno dos\n", String(QueryProtocol.err("uno\ndos")))
    }

    @Test fun exceptionsParses() {
        assertEquals(QueryRequest.Exceptions("com.x", null), QueryProtocol.parse("exceptions com.x live"))
        assertEquals(QueryRequest.Exceptions("com.x", 12), QueryProtocol.parse("exceptions com.x 12"))
        assertNull(QueryProtocol.parse("exceptions com.x 0"))
        assertNull(QueryProtocol.parse("exceptions com.x -1"))
        assertNull(QueryProtocol.parse("exceptions com.x latest"))
        assertNull(QueryProtocol.parse("exceptions com.x"))
        assertNull(QueryProtocol.parse("exceptions ../x live"))
    }

    @Test fun followParses() {
        assertEquals(QueryRequest.Follow("com.x", null, -12345, null), QueryProtocol.parse("follow com.x live -12345"))
        assertEquals(QueryRequest.Follow("com.x", 3, 77, null), QueryProtocol.parse("follow com.x 3 77"))
        assertEquals(QueryRequest.Follow("com.x", null, null, "com.a.Steps.parse"), QueryProtocol.parse("follow com.x live --method com.a.Steps.parse --ret"))
        assertEquals(QueryRequest.Follow("com.x", 2, null, "a.b\$C.m"), QueryProtocol.parse("follow com.x 2 --method a.b\$C.m --ret"))
    }

    @Test fun followRejectsBadTokens() {
        assertNull(QueryProtocol.parse("follow ../x live 1"))
        assertNull(QueryProtocol.parse("follow com.x latest 1"))
        assertNull(QueryProtocol.parse("follow com.x 0 1"))
        assertNull(QueryProtocol.parse("follow com.x live abc"))
        assertNull(QueryProtocol.parse("follow com.x live 99999999999"))
        assertNull(QueryProtocol.parse("follow com.x live --method a;b --ret"))
        assertNull(QueryProtocol.parse("follow com.x live --method a.b"))
        assertNull(QueryProtocol.parse("follow com.x live 1 2"))
    }

    @Test fun snapshotAndShotParse() {
        assertEquals(QueryRequest.Snapshot("com.x"), QueryProtocol.parse("snapshot com.x"))
        assertEquals(QueryRequest.Shot("com.x", 7), QueryProtocol.parse("shot com.x 7"))
        assertNull(QueryProtocol.parse("shot com.x"))
        assertNull(QueryProtocol.parse("shot com.x -1"))
        assertNull(QueryProtocol.parse("shot com.x ../1"))
        assertNull(QueryProtocol.parse("snapshot com.x extra"))
    }
}
