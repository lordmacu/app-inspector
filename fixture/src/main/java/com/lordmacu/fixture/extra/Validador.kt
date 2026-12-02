package com.lordmacu.fixture.extra

/** Paquete NO conservado por proguard-rules.pro: R8 lo ofusca. Escenario `retrace`. */
object Validador {
    @Volatile private var acc = 0
    @Volatile private var last: String? = null // usar la excepción evita que R8 convierta throw+catch en un salto

    fun validar(x: Int) {
        for (i in 0 until x) acc += i + 1
        if (acc > 0) {
            throw IllegalStateException("fx-retrace") // línea 11: la afirma el e2e
        }
        acc = x
    }

    fun probar(): Int {
        validar(0)
        return try { validar((System.nanoTime().toInt() and 0xFF) or 1); 0 } catch (e: IllegalStateException) { last = e.message; 1 }
    }
}
