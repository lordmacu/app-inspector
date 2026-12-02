package com.lordmacu.fixture

import com.lordmacu.fixture.mem.*
import org.junit.Assert.*
import org.junit.Test

class MemScenarioTest {
    private val sinLog: (String) -> Unit = {}

    @Test fun memoryIsIdempotent() {
        MemScenario.memory(sinLog); MemScenario.memory(sinLog)
        val e = Cache.INSTANCIA.entradas
        assertEquals(listOf("k1", "k2", "k3"), e.map { it.clave })
        assertEquals(listOf(1, 2, 3), e.map { it.valor })
    }

    @Test fun leakAddsThousand() {
        Fuga.RETENIDAS.clear()
        val logs = ArrayList<String>()
        MemScenario.leak { logs.add(it) }
        assertEquals(1000, Fuga.RETENIDAS.size)
        assertEquals("memory-leak-done total=1000", logs[0])
    }

    @Test fun freeEmptiesLeak() {
        MemScenario.leak(sinLog)
        var gcs = 0
        MemScenario.free(sinLog, gc = { gcs++ })
        assertEquals(0, Fuga.RETENIDAS.size)
        assertEquals(1, gcs)
    }

    @Test fun generadorCreatesTwentyThousand() {
        var n = 0
        Generador.crear(durMs = 0) { assertEquals(256, it.datos.size); n++ }
        assertEquals(20_000, n)
    }

    @Test fun iniciarReturnsKnownTokenThenCallerMutates() {
        val s = Sesion()
        val t = s.iniciar(MemScenario.usuario())
        assertEquals("tk-7f3a", t.valor)
        assertEquals(1, s.intentos)
        assertEquals("tk-usado", MemScenario.capturaUna(Sesion()))
    }

    @Test fun burstCallsFiveHundred() {
        val logs = ArrayList<String>()
        MemScenario.burst { logs.add(it) }
        assertTrue(logs[0], logs[0].startsWith("capture-burst-done ms="))
        val s = Sesion().also { it.siguiente = "tk-b499" }
        assertEquals("tk-b499", s.iniciar(MemScenario.usuario()).valor)
    }

    @Test fun correoBuiltAtRuntime() {
        MemScenario.text(sinLog); MemScenario.text(sinLog)
        val c = Contacto.ACTUAL!!
        assertEquals("correo-fx@ejemplo.test", c.correo)
        assertArrayEquals(c.correo.toByteArray(Charsets.UTF_8), c.firma)
    }

    @Test fun classLiteralDoesNotInitializeConfigTardia() {
        ConfigTardia::class.java.name
        assertFalse(Testigo.clinitTardia)
    }
}
