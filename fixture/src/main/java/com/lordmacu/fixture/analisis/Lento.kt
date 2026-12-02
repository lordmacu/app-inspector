package com.lordmacu.fixture.analisis

import android.os.SystemClock

/** Tirón deliberado en el hilo principal: dura 60 ms medidos por reloj, no por iteraciones. */
object Lento {
    const val MS = 60L

    fun calcular(): Long {
        val fin = SystemClock.uptimeMillis() + MS
        var x = 0L
        while (SystemClock.uptimeMillis() < fin) x += x xor 7L
        return x
    }
}
