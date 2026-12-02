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

    @Test fun snapshotAndShotParse() {
        assertEquals(QueryRequest.Snapshot("com.x"), QueryProtocol.parse("snapshot com.x"))
        assertEquals(QueryRequest.Shot("com.x", 7), QueryProtocol.parse("shot com.x 7"))
        assertNull(QueryProtocol.parse("shot com.x"))
        assertNull(QueryProtocol.parse("shot com.x -1"))
        assertNull(QueryProtocol.parse("shot com.x ../1"))
        assertNull(QueryProtocol.parse("snapshot com.x extra"))
    }
}
