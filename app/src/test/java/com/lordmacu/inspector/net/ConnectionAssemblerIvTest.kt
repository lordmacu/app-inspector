package com.lordmacu.inspector.net

import com.lordmacu.inspector.intervene.HttpResponseBuilder
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionAssemblerIvTest {
    private val req = "GET /config HTTP/1.1\r\nHost: api.ex.com\r\n\r\n".toByteArray()
    private val fake = HttpResponseBuilder.build(200, null, listOf("Content-Type" to "application/json"), "{\"modo\":\"falso\"}".toByteArray())

    @Test fun servedBytesMarkModified() {
        val a = ConnectionAssembler()
        a.feed(NetChunk(1, true, req, 1, true))
        a.onIvServed(1, 1)
        val x = a.feed(NetChunk(1, false, fake, 2, true, served = true)).filterIsInstance<HttpExchange>().single()
        assertEquals("{\"modo\":\"falso\"}", String(x.respBody))
        assertEquals(1, x.modified?.ruleId)
        assertEquals("respuesta original no leída", x.modified?.note)
    }

    @Test fun realResponseIsNotMarked() {
        val a = ConnectionAssembler()
        a.feed(NetChunk(1, true, req, 1, true))
        val x = a.feed(NetChunk(1, false, fake, 2, true)).filterIsInstance<HttpExchange>().single()
        assertNull(x.modified)
    }

    @Test fun netIvReadIsIncomingWithTheConnTls() {
        val def = AgentMessage.HookDef(9, "net", "net.iv.read")
        val h = AgentMessage.Hook(5, 1, 9, 1, 77, listOf(WireValue.Bytes(fake, false, fake.size.toLong())))
        assertTrue(HookToNetChunk.recognizes(def))
        val c = HookToNetChunk.map(h, def, HookToNetChunk.Conn(77, "api.ex.com", 443, true))!!.chunk
        assertFalse(c.outgoing); assertTrue(c.served); assertTrue(c.tls); assertEquals(77L, c.connId)
        assertFalse(HookToNetChunk.map(h, def, null)!!.chunk.tls)
        val real = HookToNetChunk.map(h, AgentMessage.HookDef(8, "net", "tls.read"))!!.chunk
        assertFalse(real.served)
    }
}
