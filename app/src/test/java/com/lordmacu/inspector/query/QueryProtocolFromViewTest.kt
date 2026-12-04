package com.lordmacu.inspector.query

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueryProtocolFromViewTest {
    @Test fun parsesFromView() {
        assertEquals(QueryRequest.StateFromView("com.x", null, false), QueryProtocol.parse("state com.x from-view"))
        assertEquals(QueryRequest.StateFromView("com.x", "RecyclerView", true), QueryProtocol.parse("state com.x from-view --class RecyclerView --watch"))
        assertNull(QueryProtocol.parse("state com.x from-view --bogus"))
        assertNull(QueryProtocol.parse("state com.x from-view --class"))
    }
}
