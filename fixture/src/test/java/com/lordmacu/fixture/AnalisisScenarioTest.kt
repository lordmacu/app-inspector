package com.lordmacu.fixture

import com.lordmacu.fixture.analisis.AnalisisScenario
import com.lordmacu.fixture.analisis.Cadena
import com.lordmacu.fixture.analisis.Origen
import com.lordmacu.fixture.analisis.TokenServer
import org.junit.Assert.assertEquals
import org.junit.Test

class AnalisisScenarioTest {
    @Test fun origenTokenValue() = assertEquals("fx-origen-7731", Origen.token())

    @Test fun cadenaPassesValueThrough() {
        assertEquals(14, Cadena.a(Origen.token()))
        assertEquals(11, Cadena.usar(TokenServer.TOKEN))
    }

    @Test fun tokenServerServesGzipJson() {
        val s = TokenServer(19444)
        s.start()
        try {
            assertEquals("{\"token\":\"fx-red-5521\"}", s.get("/token"))
            assertEquals("{\"token\":\"fx-red-6642\"}", s.get("/token2"))
        } finally { s.shutdown() }
    }

    @Test fun variantBAddsExtraAndToken2() {
        assertEquals(AnalisisScenario.STEPS + listOf("extra", "token2"), AnalisisScenario.STEPS_B)
    }
}
