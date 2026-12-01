package com.lordmacu.fixture

import com.lordmacu.fixture.net.NetScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetScenarioTest {
    @Test fun valoresConocidos() {
        val r = NetScenario(port = 19443, udpPort = 19999).run()
        assertEquals("{\"msg\":\"hola-http1\"}", r.hello)
        assertEquals("{\"echo\":42}", r.echo)
        assertEquals("pong-ws", r.ws)
        assertEquals("legacy-ok", r.legacy)
        assertEquals("nio-ok", r.nio)
        assertEquals("udp-hola", r.udp)
        assertTrue(r.wsExt, r.wsExt.contains("permessage-deflate"))
        assertEquals(1048576, r.bigSize)
        assertEquals("HTTP/1.1 200 OK bigup=1048576", r.bigUp)
    }
}
