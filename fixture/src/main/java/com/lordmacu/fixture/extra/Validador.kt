package com.lordmacu.fixture.extra

/** Paquete NO conservado por proguard-rules.pro: R8 lo ofusca. Escenario `retrace`. */
object Validador {
    @Volatile private var acc = 0
    @Volatile private var last: String? = null // usar la excepción evita que R8 convierta throw+catch en un salto

    fun validar(x: Int) {
        var s = 0
        for (i in 0 until x) s += i + 1
        acc = s
        if (s > 0) {
            throw IllegalStateException("fx-retrace") // línea 13: la afirma el e2e
        }
    }

    fun probar(): Int {
        validar(0)
        return try { validar((System.nanoTime().toInt() and 0xFF) or 1); 0 } catch (e: IllegalStateException) { last = e.message; 1 }
    }
}
