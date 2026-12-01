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

    private fun lines(s: String) = s.lines().map { it.trim() }.filter { it.isNotEmpty() }

    @Test fun `H1 GET`() {
        val t = NetFormat.exchangeAsText(entry(ex(rq = listOf("Host" to "a.com"), rs = listOf("Content-Type" to "text/plain"), respBody = "hola".toByteArray())))
        assertEquals(listOf("GET https://a.com/x HTTP/1.1", "Host: a.com", "--- respuesta: 200 ---", "Content-Type: text/plain", "hola"), lines(t))
    }

    @Test fun `H2 POST con JSON y pseudo-cabeceras`() {
        val e = entry(ex("POST", "https://a.com/p", 201, "h2",
            rq = listOf(":method" to "POST", ":path" to "/p", "content-type" to "application/json"),
            reqBody = """{"a":1}""".toByteArray()))
        val t = lines(NetFormat.exchangeAsText(e))
        assertEquals(listOf("POST https://a.com/p h2", ":method: POST", ":path: /p", "content-type: application/json", "{\"a\":1}", "--- respuesta: 201 ---"), t)
        val c = lines(NetFormat.exchangeAsCurl(e))
        assertTrue(c[0].startsWith("# bash/zsh/sh"))
        assertTrue(c.contains("curl \\") && c.contains("--http2 \\") && c.contains("-X 'POST' \\"))
        assertTrue(c.contains("-H 'content-type: application/json' \\"))
        assertFalse(c.any { it.contains(":method") })
        assertTrue(c.contains("--data-binary '{\"a\":1}'"))
    }

    @Test fun `h2 sobre http usa prior knowledge y HEAD usa -I`() {
        val c = NetFormat.exchangeAsCurl(entry(ex("GET", "http://a.com/", protocol = "h2")))
        assertTrue(c.contains("--http2-prior-knowledge"))
        val h = NetFormat.exchangeAsCurl(entry(ex("HEAD")))
        assertTrue(h.contains("-I \\"))
        assertFalse(h.contains("-X HEAD"))
    }

    @Test fun `cuerpo binario va en hex y en curl por base64`() {
        val e = entry(ex("PUT", rq = listOf("content-type" to "application/octet-stream"), reqBody = byteArrayOf(0, 1, -1, 2)))
        assertTrue(NetFormat.exchangeAsText(e).contains("(binario, 4 B, en hex)"))
        val c = lines(NetFormat.exchangeAsCurl(e))
        assertTrue(c.any { it.startsWith("base64 -d <<'B64' | curl") })
        assertTrue(c.contains("AAH/Ag==") && c.contains("B64"))
        assertTrue(c.any { it.contains("--data-binary @-") })
        assertFalse(c.any { it.contains("printf") })
    }

    @Test fun `utf8 invalido pasa por la ruta binaria`() {
        val bad = "ok ".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28)
        val c = NetFormat.exchangeAsCurl(entry(ex("POST", rq = listOf("content-type" to "text/plain"), reqBody = bad)))
        assertTrue(c.contains("base64 -d"))
    }

    @Test fun `cuerpo grande se omite del curl`() {
        val c = NetFormat.exchangeAsCurl(entry(ex("POST", reqBody = ByteArray(NetFormat.MAX_CURL_BODY + 1) { 1 })))
        assertTrue(c.contains("# cuerpo binario omitido"))
        assertFalse(c.contains("--data-binary"))
    }

    @Test fun `curl avisa cuerpo incompleto`() {
        assertTrue(NetFormat.exchangeAsCurl(entry(ex("POST", truncated = true, reqBody = "x".toByteArray()))).contains("# AVISO: cuerpo incompleto"))
        assertTrue(NetFormat.exchangeAsCurl(entry(ex("POST", reqBody = "x".toByteArray()), cut = true)).contains("# AVISO: cuerpo incompleto"))
        assertFalse(NetFormat.exchangeAsCurl(entry(ex())).contains("AVISO"))
    }

    @Test fun `content-encoding se quita del curl y se anota en el texto`() {
        val e = entry(ex("POST", rq = listOf("Content-Encoding" to "gzip", "Content-Length" to "9"), reqBody = "plano".toByteArray()))
        val c = NetFormat.exchangeAsCurl(e)
        assertFalse(c.contains("Content-Encoding", ignoreCase = true)); assertFalse(c.contains("Content-Length", ignoreCase = true))
        assertTrue(NetFormat.exchangeAsText(e).contains("(cuerpo descomprimido; content-encoding original: gzip)"))
    }

    @Test fun `WebSocket lista mensajes con direccion`() {
        val m = listOf(WsMessage(1, true, 1, "hi", ByteArray(0), 0), WsMessage(1, false, 1, "yo", ByteArray(0), 1))
        val t = lines(NetFormat.exchangeAsText(entry(ex(status = 101), m)))
        val i = t.indexOf("--- mensajes WebSocket (2) ---")
        assertEquals(listOf("↑ texto: hi", "↓ texto: yo"), t.drop(i + 1))
    }

    @Test fun `truncado se avisa`() {
        assertTrue(NetFormat.exchangeAsText(entry(ex(truncated = true))).contains("el flujo se cortó"))
        assertTrue(NetFormat.exchangeAsText(entry(ex(), cut = true)).contains("el flujo se cortó"))
    }

    @Test fun `tope de tamano`() {
        val t = NetFormat.exchangeAsText(entry(ex(respBody = ByteArray(300_000) { 'a'.code.toByte() })))
        assertTrue(t.length <= NetFormat.MAX_COPY + 20)
        assertTrue(t.endsWith("… (recortado)"))
    }

    @Test fun `el recorte no parte un par sustituto`() {
        // Prefijo de largo impar para que el limite caiga entre las dos mitades de un emoji.
        for (k in 0..1) {
            val body = "a".repeat(NetFormat.MAX_COPY - 120 + k) + "😀".repeat(100)
            val t = NetFormat.exchangeAsText(entry(ex(respBody = body.toByteArray())))
            assertFalse(t.removeSuffix("\n… (recortado)").last().isHighSurrogate())
        }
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

    @Test fun `tono por clase de estado`() {
        assertEquals(Tone.BLUE, statusTone(101)); assertEquals(Tone.GREEN, statusTone(204)); assertEquals(Tone.BLUE, statusTone(302))
        assertEquals(Tone.ORANGE, statusTone(404)); assertEquals(Tone.RED, statusTone(503))
    }

    @Test fun `metodo hostil queda entre comillas simples`() {
        val c = NetFormat.exchangeAsCurl(entry(ex("GET`id`;x'|&\$(y)", "https://a.com/")))
        assertTrue(c.contains("-X 'GET`id`;x'\\''|&\$(y)'"))
        // Nada de lo capturado queda fuera de comillas.
        assertFalse(c.lines().any { it.trim().startsWith("-X GET") })
    }

    @Test fun `solo gzip deflate identity se consideran descomprimidos`() {
        val br = entry(ex("POST", rq = listOf("Content-Type" to "application/json", "Content-Encoding" to "br"), reqBody = "{}".toByteArray()))
        val c = NetFormat.exchangeAsCurl(br)
        assertTrue(c.contains("-H 'Content-Encoding: br'"))
        assertTrue(c.contains("base64 -d")) // br: cuerpo comprimido, va como binario
        assertFalse(NetFormat.exchangeAsText(br).contains("descomprimido"))
        val gz = entry(ex("POST", rq = listOf("Content-Encoding" to "gzip, identity"), reqBody = "x".toByteArray()))
        assertFalse(NetFormat.exchangeAsCurl(gz).contains("Content-Encoding"))
        assertTrue(NetFormat.exchangeAsText(gz).contains("descomprimido"))
    }

    @Test fun `curl que no cabe omite el cuerpo sin cortar comillas`() {
        val big = "'".repeat(NetFormat.MAX_CURL_BODY) // cada ' se escapa a 4 caracteres: supera MAX_COPY
        val c = NetFormat.exchangeAsCurl(entry(ex("POST", reqBody = big.toByteArray())))
        assertTrue(c.length <= NetFormat.MAX_COPY)
        assertTrue(c.contains("# cuerpo omitido"))
        assertFalse(c.contains("--data-binary")); assertFalse(c.contains("(recortado)"))
    }

    @Test fun `texto con NUL va por base64`() {
        val c = NetFormat.exchangeAsCurl(entry(ex("POST", rq = listOf("Content-Type" to "text/plain"), reqBody = byteArrayOf(97, 0, 98))))
        assertTrue(c.contains("base64 -d"))
    }
}
