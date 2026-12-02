package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Test

class NetSummarizerTest {
    private fun x(url: String, m: String = "get") =
        HttpExchange(7, m, url, 200, emptyList(), emptyList(), ByteArray(3), ByteArray(5), 10, 20, false)

    @Test fun numericSegmentsBecomeN() {
        assertEquals("GET 127.0.0.1/items/{n}/x", NetSummarizer.row(1, 5, x("https://127.0.0.1:8443/items/42/x")).endpoint)
        assertEquals("GET h/v2/abc", NetSummarizer.endpoint("GET", "h", "/v2/abc"))
    }

    @Test fun queryStripped() {
        val r = NetSummarizer.row(1, 5, x("http://api.x.com/a/b?id=3&q=1#f", "post"))
        assertEquals("POST api.x.com/a/b", r.endpoint); assertEquals("/a/b", r.path); assertEquals("api.x.com", r.host)
        assertEquals(3, r.reqBytes); assertEquals(5, r.respBytes); assertEquals(5, r.lastSeq)
    }

    @Test fun edgeUrls() {
        assertEquals("/", NetSummarizer.row(1, 1, x("https://h.com")).path)
        assertEquals("[::1]", NetSummarizer.row(1, 1, x("http://[::1]:80/a")).host)
        assertEquals("h.com", NetSummarizer.row(1, 1, x("https://u:p@h.com/a")).host)
        assertEquals("", NetSummarizer.row(1, 1, x("/rel/path")).host)
    }

    @Test fun idsAndHostNormalised() {
        assertEquals("GET api.x.com/u/{id}/p", NetSummarizer.row(1, 1, x("https://API.X.com/u/3f2504e0-4f89-11d3-9a0c-0305e82c3301/p")).endpoint)
        assertEquals("GET h/o/{id}", NetSummarizer.endpoint("GET", "h", "/o/deadbeef01"))
        assertEquals("GET h/o/abcdefgh", NetSummarizer.endpoint("GET", "h", "/o/abcdefgh"))
        assertEquals("GET h/{id}", NetSummarizer.endpoint("GET", "h", "/aB3dE5gH7jK9mN1pQ3sT"))
    }
}
