package com.lordmacu.inspector.query

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryProtocolPrefsTest {
    @Test fun parsesPrefs() {
        assertEquals(QueryRequest.Prefs("com.x.app", null), QueryProtocol.parse("prefs com.x.app"))
        assertEquals(QueryRequest.Prefs("com.x.app", "a_b"), QueryProtocol.parse("prefs com.x.app a_b"))
        assertNull(QueryProtocol.parse("prefs com.x.app ../x"))
        assertNull(QueryProtocol.parse("prefs ../x"))
        assertNull(QueryProtocol.parse("prefs com.x.app a b"))
    }

    @Test fun parsesReadFile() {
        assertEquals(QueryRequest.ReadFile("com.x.app", "files/a b.txt", 5, 100, "hex"),
            QueryProtocol.parse("read-file com.x.app files/a%20b.txt --offset 5 --len 100 --enc hex"))
        assertEquals(QueryRequest.ReadFile("com.x.app", "f", 0, 4096, "text"), QueryProtocol.parse("read-file com.x.app f"))
        assertEquals(65536, (QueryProtocol.parse("read-file com.x.app f --len 999999") as QueryRequest.ReadFile).len)
        assertNull(QueryProtocol.parse("read-file com.x.app f --enc bin"))
        assertNull(QueryProtocol.parse("read-file com.x.app f --offset -1"))
        assertNull(QueryProtocol.parse("read-file com.x.app f --len x"))
        assertNull(QueryProtocol.parse("read-file com.x.app"))
        assertNull(QueryProtocol.parse("read-file com.x.app ${"a".repeat(301)}"))
        assertTrue("read-file" in QueryProtocol.NEW_COMMANDS && "prefs" in QueryProtocol.NEW_COMMANDS)
    }
}
