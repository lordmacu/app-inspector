package com.lordmacu.fixture

import com.lordmacu.fixture.api.*
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ApiScenarioTest {
    @Test fun sumarBothOverloads() {
        assertEquals(5, Calculadora.sumar(2, 3))
        assertEquals(5L, Calculadora.sumar(2L, 3L))
    }

    @Test fun contadorStartsAtTenAndIncrements() {
        Contador.INSTANCIA.valor = 10
        assertEquals(11, Contador.INSTANCIA.incrementar())
        assertEquals(11, Contador.INSTANCIA.valor)
    }

    @Test fun configModo() = assertEquals("fx-api", Config.MODO)

    @Test fun fallaThrowsWithMessage() {
        try { Falla.lanzar(); fail() } catch (e: IllegalStateException) { assertEquals("fx-call-boom", e.message) }
    }

    @Test fun lentoInterruptedSaysSo() {
        assertEquals("despierto", Lento.dormir(1))
        Thread.currentThread().interrupt()
        assertEquals("interrumpido", Lento.dormir(1000))
    }

    @Test fun relojReturnsN() = assertEquals(7, Reloj.tic(7))
}
