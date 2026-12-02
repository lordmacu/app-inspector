package com.lordmacu.fixture.analisis

import android.widget.TextView

/** Destino en la UI del valor de red: el e2e sigue fx-red-5521 hasta Pantalla.mostrar (hilo principal). */
object Pantalla {
    @Volatile var tv: TextView? = null
    fun mostrar(s: String) { tv?.text = s }
}
