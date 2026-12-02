package com.lordmacu.fixture.analisis

import android.view.View

/** Listener con nombre propio: los e2e lo buscan como origen del toque. */
class AlTocar(private val b: Boolean) : View.OnClickListener {
    override fun onClick(v: View) {
        Lento.calcular()
        AnalisisScenario.ramas(b)
    }
}
