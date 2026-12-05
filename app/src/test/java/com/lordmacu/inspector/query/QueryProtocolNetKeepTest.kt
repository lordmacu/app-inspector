package com.lordmacu.inspector.query

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueryProtocolNetKeepTest {
    @Test fun `net-pin`() {
        val p = QueryProtocol.parse("net-pin com.x.app 3 12") as QueryRequest.NetPin
        assertEquals(12L, p.id); assertEquals(true, p.on); assertEquals("com.x.app", p.pkg)
        assertEquals(false, (QueryProtocol.parse("net-pin com.x.app 3 12 --off") as QueryRequest.NetPin).on)
        assertNull(QueryProtocol.parse("net-pin com.x.app 3"))
        assertNull(QueryProtocol.parse("net-pin com.x.app 3 0"))
        assertNull(QueryProtocol.parse("net-pin com.x.app 3 abc"))
        assertNull(QueryProtocol.parse("net-pin com.x.app 3 12 --raro"))
        assertNull(QueryProtocol.parse("net-pin com.x.app zz 12"))
    }

    @Test fun `net-capture-rule`() {
        assertEquals(QueryRequest.NetCaptureRule("com.x.app", "list"), QueryProtocol.parse("net-capture-rule com.x.app list"))
        assertNull(QueryProtocol.parse("net-capture-rule com.x.app list extra"))
        assertEquals(QueryRequest.NetCaptureRule("com.x.app", "clear"), QueryProtocol.parse("net-capture-rule com.x.app clear"))
        assertEquals(QueryRequest.NetCaptureRule("com.x.app", "clear", "api"), QueryProtocol.parse("net-capture-rule com.x.app clear api"))
        assertEquals(QueryRequest.NetCaptureRule("com.x.app", "add", "api/*"), QueryProtocol.parse("net-capture-rule com.x.app api/%2A"))
        assertEquals(QueryRequest.NetCaptureRule("com.x.app", "add", "a b"), QueryProtocol.parse("net-capture-rule com.x.app a%20b"))
        assertNull(QueryProtocol.parse("net-capture-rule com.x.app"))
        assertNull(QueryProtocol.parse("net-capture-rule com.x.app ${"a".repeat(301)}"))
        assertEquals(300, (QueryProtocol.parse("net-capture-rule com.x.app ${"a".repeat(300)}") as QueryRequest.NetCaptureRule).pattern!!.length)
        assertNull(QueryProtocol.parse("net-capture-rule com.x.app a%00b"))
        assertNull(QueryProtocol.parse("net-capture-rule com.x.app %20"))
        assertNull(QueryProtocol.parse("net-capture-rule com.x.app a b"))
    }
}
