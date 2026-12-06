package com.lordmacu.fixture.colision

import com.lordmacu.fixture.colision.dos.Firma as FirmaDos
import com.lordmacu.fixture.colision.uno.Firma as FirmaUno

// Oraculo del e2e `capture --declares`: registra javaClass.name (ofuscado) de las dos clases y llama a mkSumStrings N veces.
object ColisionScenario {
    @JvmStatic @Volatile var retenidas: List<Any>? = null

    fun correr(n: Int, log: (String) -> Unit) {
        val uno = FirmaUno(); val dos = FirmaDos(); retenidas = listOf(uno, dos)
        log("colision uno=${uno.javaClass.name} dos=${dos.javaClass.name}")
        var s = 0L
        repeat(n) { i -> s += uno.otro(i) + dos.mkSumStrings("a$i", "b") }
        log("colision suma=$s")
        log("colision listo")
    }
}
