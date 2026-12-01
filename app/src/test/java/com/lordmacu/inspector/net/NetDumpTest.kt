package com.lordmacu.inspector.net

import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetDumpTest {
    private val defs = mapOf(
        1 to HookDef(1, "net", "net.conn"), 2 to HookDef(2, "net", "tls.write"), 3 to HookDef(3, "net", "tls.read"),
        4 to HookDef(4, "net", "udp.send"), 5 to HookDef(5, "prefs", "prefs.put"), 6 to HookDef(6, "net", "mystery.zap"),
        7 to HookDef(7, "net", "socket.write"),
    )

    private fun bytes(s: String, trunc: Boolean = false, total: Int = s.length) =
        WireValue.Bytes(s.toByteArray(Charsets.ISO_8859_1), trunc, total.toLong())

    private fun conn(id: Long, host: String, port: Int, tls: Boolean) =
        Hook(1, 1, 1, 1, id, listOf(WireValue.Str(host, false), WireValue.IntV(port), WireValue.BoolV(tls)))

    @Test fun http1OverTlsIsDecodedWithPeerAndLock() {
        val d = NetDump()
        val out = ArrayList<String>()
        out += d.hook(conn(7, "127.0.0.1", 9443, true), defs)
        out += d.hook(Hook(1_000_000_000, 1, 2, 0, 7, listOf(bytes("GET /hello HTTP/1.1\r\nHost: 127.0.0.1:9443\r\n\r\n"))), defs)
        out += d.hook(
            Hook(13_000_000_000, 1, 3, 1, 7, listOf(bytes("HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\n{\"msg\":\"hola-http1\"}"))), defs,
        )
        out += d.finish() // el reordenado retiene lo último hasta que vence la ventana o termina el volcado
        assertEquals("[red] conexión #7 → 127.0.0.1:9443 TLS", out[0])
        val line = out.single { it.contains("GET") }
        assertTrue(line, line.startsWith("[red] GET https://127.0.0.1:9443/hello → 200 (20 B, 12000 ms) HTTP/1.1 TLS 127.0.0.1:9443"))
        assertTrue(line, line.contains("hola-http1"))
    }

    @Test fun rawUdpAndOpenConnectionOnFinish() {
        val d = NetDump()
        d.hook(Hook(1, 1, 4, 0, 9, listOf(bytes("udp-hola"))), defs)
        val partial = d.hook(Hook(1, 1, 2, 0, 5, listOf(bytes("GET /big HTTP/1.1\r\nHost: h\r\n\r\n"))), defs)
        assertEquals(emptyList<String>(), partial)
        val fin = d.finish()
        assertTrue(fin.toString(), fin.contains("[red] crudo saliente (8 B) \"udp-hola\""))
        assertTrue(fin.toString(), fin.any { it.contains("GET https://h/big") && it.contains("cortado al cerrar") })
    }

    @Test fun encryptedSocketBytesAreSummarisedNotDecoded() {
        val d = NetDump()
        d.hook(conn(8, "10.0.0.1", 443, false), defs)
        val tlsRecord = byteArrayOf(0x16, 3, 3, 0, 5, 1, 2, 3, 4, 5)
        val h = Hook(1, 1, 7, 0, 8, listOf(WireValue.Bytes(tlsRecord, false, tlsRecord.size.toLong())))
        assertEquals(emptyList<String>(), d.hook(h, defs))
        val fin = d.finish()
        assertEquals(1, fin.size)
        assertTrue(fin[0], fin[0].startsWith("[red] cifrado 10.0.0.1:443 (salida 10 B, entrada 0 B"))
    }

    @Test fun nonNetHooksUseHookLineAndUnknownNetHookShownOnce() {
        val d = NetDump()
        val e = d.hook(Hook(1, 1, 5, 0, 0, listOf(WireValue.Str("k", false), WireValue.Str("v", false), WireValue.Str("/d/fx.xml", false))), defs)
        assertEquals(listOf("[prefs] prefs.put k=v (fx.xml)"), e)
        val h = Hook(1, 1, 6, 0, 3, listOf(bytes("x")))
        assertEquals(1, d.hook(h, defs).size)
        assertEquals(0, d.hook(h, defs).size)
    }

    @Test fun webSocketMessagesShowDirection() {
        val d = NetDump()
        val out = ArrayList<String>()
        val up = "GET /ws HTTP/1.1" + RN + "Host: h" + RN + "Upgrade: websocket" + RN + "Connection: Upgrade" + RN + "Sec-WebSocket-Key: x" + RN + RN
        val sw = "HTTP/1.1 101 Switching Protocols" + RN + "Upgrade: websocket" + RN + "Connection: Upgrade" + RN + RN
        fun w(id: Int, ts: Long, b: ByteArray) = Hook(ts, 1, id, 0, 5, listOf(WireValue.Bytes(b, false, b.size.toLong())))
        for (h in listOf(
            w(2, 100, up.toByteArray()), w(3, 101, sw.toByteArray()),
            w(2, 102, wsFrame(1, "ping-ws".toByteArray(), mask = byteArrayOf(1, 2, 3, 4))), w(3, 103, wsFrame(1, "pong-ws".toByteArray())),
        )) out += d.hook(h, defs)
        out += d.finish()
        assertTrue(out.toString(), out.any { it.startsWith("[red] WebSocket saliente texto") && it.contains("ping-ws") })
        assertTrue(out.toString(), out.any { it.startsWith("[red] WebSocket entrante texto") && it.contains("pong-ws") })
    }

    @Test fun truncatedChunkIsMarked() {
        val d = NetDump()
        val b = "GET /big HTTP/1.1" + RN + "Host: h" + RN + RN
        d.hook(Hook(1, 1, 2, 0, 5, listOf(WireValue.Bytes(b.toByteArray(), true, 99999))), defs)
        val fin = d.finish()
        assertTrue(fin.toString(), fin.any { it.contains("TRUNCADO") })
    }

    @Test fun headersFlagPrintsHttp1HeadersIndentedEscapedAndCapped() {
        val big = "x".repeat(5000)
        val req = "GET /hello HTTP/1.1" + RN + "Host: h" + RN + "Accept: application/json" + RN + "X-Ctl: a\u0001b" + RN + RN
        val resp = "HTTP/1.1 200 OK" + RN + "Content-Type: application/json" + RN + "X-Big: " + big + RN + "Content-Length: 2" + RN + RN + "{}"
        fun run(headers: Boolean): List<String> {
            val d = NetDump(headers = headers)
            val out = ArrayList<String>()
            out += d.hook(Hook(1, 1, 2, 0, 5, listOf(bytes(req))), defs)
            out += d.hook(Hook(2, 1, 3, 1, 5, listOf(bytes(resp))), defs)
            out += d.finish()
            return out
        }
        assertEquals(1, run(false).size) // sin --headers: una sola línea
        val out = run(true)
        assertTrue(out[0], out[0].startsWith("[red] GET https://h/hello → 200"))
        assertEquals(
            listOf("    > Host: h", "    > Accept: application/json", "    > X-Ctl: a\\u0001b", "    < Content-Type: application/json"),
            out.subList(1, 5),
        )
        assertEquals("    < X-Big: " + "x".repeat(4096) + "…", out[5])
        assertEquals("    < Content-Length: 2", out[6])
        assertEquals(7, out.size)
    }

    @Test fun headersFlagPrintsHttp2PseudoHeaders() {
        val d = NetDump(headers = true)
        val preface = ("PRI * HTTP/2.0" + RN + RN + "SM" + RN + RN).toByteArray()
        val reqHdr = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to "/echo", ":authority" to "a.com", "accept" to "application/json"))
        val respHdr = hpackLiterals(listOf(":status" to "200", "content-type" to "application/json"))
        val cl = cat(preface, h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 5, 1, reqHdr))
        val sv = cat(h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 4, 1, respHdr), h2Frame(0, 1, 1, "{}".toByteArray()))
        val out = ArrayList<String>()
        out += d.hook(Hook(1, 1, 2, 0, 5, listOf(WireValue.Bytes(cl, false, cl.size.toLong()))), defs)
        out += d.hook(Hook(2, 1, 3, 1, 5, listOf(WireValue.Bytes(sv, false, sv.size.toLong()))), defs)
        out += d.finish()
        assertTrue(out[0], out[0].startsWith("[red] POST https://a.com/echo → 200") && out[0].contains("HTTP/2"))
        assertEquals(
            listOf(
                "    > :method: POST", "    > :scheme: https", "    > :path: /echo", "    > :authority: a.com", "    > accept: application/json",
                "    < :status: 200", "    < content-type: application/json",
            ),
            out.drop(1),
        )
    }

    private companion object {
        const val RN = "\r\n"
    }
}
