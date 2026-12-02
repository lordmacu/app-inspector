package com.lordmacu.fixture.extra

/** Paquete NO conservado por proguard-rules.pro: R8 lo ofusca (y puede inlinear `validar` en `probar`). Escenario `retrace`. */
object Validador {
    fun validar(x: Int) {
        if (x > 0) {
            throw IllegalStateException("fx-retrace") // línea 7: la afirma el e2e
        }
    }

    fun probar(): Int = try { validar(1); 0 } catch (_: IllegalStateException) { 1 }
}
