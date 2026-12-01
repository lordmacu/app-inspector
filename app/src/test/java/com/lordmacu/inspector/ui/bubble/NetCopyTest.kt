package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.WsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetCopyTest {
    private fun ex(
        method: String = "GET", url: String = "https://a.com/x", status: Int = 200, protocol: String = "HTTP/1.1",
        rq: List<Pair<String, String>> = emptyList(), rs: List<Pair<String, String>> = emptyList(),
        reqBody: ByteArray = ByteArray(0), respBody: ByteArray = ByteArray(0), truncated: Boolean = false,
    ) = HttpExchange(1, method, url, status, rq, rs, reqBody, respBody, 0, 5_000_000, truncated, protocol)

    private fun entry(e: HttpExchange, ws: List<WsMessage> = emptyList(), cut: Boolean = false) =
        NetEntry(1, 1, e, tls = true, ws = ws.isNotEmpty(), cut = cut, wsMessages = ws)

    @Test fun `H1 GET`() {
        val t = NetFormat.exchangeAsText(entry(ex(rq = listOf("Host" to "a.com"), rs = listOf("Content-Type" to "text/plain"), respBody = "hola".toByteArray())))
        assertEquals("GET https://a.com/x HTTP/1.1\nHost: a.com\n\n\n--- respuesta: 200 ---\nContent-Type: text/plain\n\nhola\n", t)
    }

    @Test fun `H2 POST con JSON y pseudo-cabeceras`() {
        val e = entry(ex("POST", "https://a.com/p", 201, "h2",
            rq = listOf(":method" to "POST", ":path" to "/p", "content-type" to "application/json"),
            reqBody = """{"a":1}""".toByteArray()))
        val t = NetFormat.exchangeAsText(e)
        assertTrue(t.startsWith("POST https://a.com/p h2\n:method: POST\n:path: /p\ncontent-type: application/json\n\n{\"a\":1}\n--- respuesta: 201 ---"))
        val c = NetFormat.exchangeAsCurl(e)
        assertTrue(c.startsWith("curl \\\n  --http2 \\\n  -X POST \\\n  -H 'content-type: application/json'"))
        assertFalse(c.contains(":method"))
        assertTrue(c.contains("--data-binary '{\"a\":1}'"))
    }

    @Test fun `cuerpo binario va en hex`() {
        val e = entry(ex("PUT", rq = listOf("content-type" to "application/octet-stream"), reqBody = byteArrayOf(0, 1, -1, 2)))
        assertTrue(NetFormat.exchangeAsText(e).contains("(binario, 4 B, en hex)"))
        val c = NetFormat.exchangeAsCurl(e)
        assertTrue(c.contains("printf '%b' '\\x00\\x01\\xff\\x02' | curl"))
        assertTrue(c.contains("--data-binary @-"))
    }

    @Test fun `WebSocket lista mensajes con direccion`() {
        val m = listOf(WsMessage(1, true, 1, "hi", ByteArray(0), 0), WsMessage(1, false, 1, "yo", ByteArray(0), 1))
        val t = NetFormat.exchangeAsText(entry(ex(status = 101), m))
        assertTrue(t.contains("--- mensajes WebSocket (2) ---\n↑ texto: hi\n↓ texto: yo\n"))
    }

    @Test fun `truncado se avisa`() {
        assertTrue(NetFormat.exchangeAsText(entry(ex(truncated = true))).contains("el flujo se cortó"))
        assertTrue(NetFormat.exchangeAsText(entry(ex(), cut = true)).contains("el flujo se cortó"))
    }

    @Test fun `tope de tamano`() {
        val t = NetFormat.exchangeAsText(entry(ex(respBody = ByteArray(2 shl 20) { 'a'.code.toByte() })))
        assertTrue(t.length <= NetFormat.MAX_COPY + 20)
        assertTrue(t.endsWith("… (recortado)"))
    }

    @Test fun `curl escapa comillas simples y omite cabeceras de salto`() {
        val e = entry(ex("POST", "https://a.com/q?x='1'", rq = listOf("Host" to "a.com", "Connection" to "keep-alive", "X-T" to "it's"),
            reqBody = "o'k".toByteArray()))
        val c = NetFormat.exchangeAsCurl(e)
        assertTrue(c.contains("-H 'X-T: it'\\''s'"))
        assertTrue(c.contains("'https://a.com/q?x='\\''1'\\'''"))
        assertTrue(c.contains("--data-binary 'o'\\''k'"))
        assertFalse(c.contains("Connection")); assertFalse(c.contains("Host"))
    }

    @Test fun `host y ruta`() {
        assertEquals("a.com" to "/x", NetFormat.hostAndPath(entry(ex())))
        assertEquals("a.com:8443" to "/x", NetFormat.hostAndPath(NetEntry(1, 1, ex(), true, peer = "1.2.3.4:8443")))
    }
}
