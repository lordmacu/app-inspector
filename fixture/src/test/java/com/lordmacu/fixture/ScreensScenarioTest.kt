package com.lordmacu.fixture

import com.lordmacu.fixture.screens.ScreensScenario
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreensScenarioTest {
    @Test fun secuencia() {
        assertEquals(listOf("lista", "click-titulo", "click-detalle", "detalle", "aviso", "compose", "inicio"), ScreensScenario.STEPS)
        assertEquals(listOf("detalle/{id}", "pop"), ScreensScenario.AUTO_STEPS)
    }
}
