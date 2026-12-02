package com.lordmacu.fixture

import com.lordmacu.fixture.iv.Bandera
import com.lordmacu.fixture.iv.Calculo
import com.lordmacu.fixture.iv.IvScenario
import com.lordmacu.fixture.iv.Saludo
import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Test

class IvScenarioTest {
    @Test fun dobleTexto() {
        assertEquals(42, Calculo.doble(21)); assertEquals("hola fx", Saludo.texto("fx")); assertEquals(false, Bandera.activa())
    }

    @Test fun configServedOverHttp1AndH2() {
        val env = IvScenario.open()
        try {
            val c1 = IvScenario.client(env, listOf(Protocol.HTTP_1_1))
            val c2 = IvScenario.client(env, listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            assertEquals("{\"modo\":\"real\"}" to Protocol.HTTP_1_1, IvScenario.get(c1, env.port, "/config"))
            assertEquals("{\"modo\":\"real2\"}" to Protocol.HTTP_2, IvScenario.get(c2, env.port, "/config2"))
            c1.connectionPool.evictAll(); c2.connectionPool.evictAll()
        } finally {
            try { env.server.shutdown() } catch (_: java.io.IOException) { }
        }
    }

    @Test fun logLineFormat() = assertEquals("iv doble=42 texto=hola fx activa=false", IvScenario.line(42, "hola fx", false))
}
