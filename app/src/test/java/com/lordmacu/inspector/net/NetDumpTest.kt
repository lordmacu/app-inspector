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
        assertEquals("[red] conexión #7 → 127.0.0.1:9443 TLS", out[0])
        val line = out.single { it.contains("GET") }
        assertTrue(line, line.startsWith("[red] GET https://127.0.0.1:9443/hello → 200 (20 B, 12000 ms) HTTP/1.1 TLS 127.0.0.1:9443"))
        assertTrue(line, line.contains("hola-http1"))
        assertEquals(emptyList<String>(), d.finish())
    }

    @Test fun rawUdpAndOpenConnectionOnFinish() {
        val d = NetDump()
        assertEquals(listOf("[red] crudo saliente (8 B) \"udp-hola\""), d.hook(Hook(1, 1, 4, 0, 9, listOf(bytes("udp-hola"))), defs))
        val partial = d.hook(Hook(1, 1, 2, 0, 5, listOf(bytes("GET /big HTTP/1.1\r\nHost: h\r\n\r\n"))), defs)
        assertEquals(emptyList<String>(), partial)
        val fin = d.finish()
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
}
