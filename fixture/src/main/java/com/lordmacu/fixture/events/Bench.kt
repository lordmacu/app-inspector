package com.lordmacu.fixture.events

import android.util.Log

/** Micro-benchmark de throw/catch (costo de los eventos de excepcion del agente): N lanzamientos atrapados en un bucle. */
object Bench {
    @Volatile
    private var sink = 0

    @JvmStatic
    @Synchronized
    fun thrower(i: Int): Int {
        sink += i
        throw IllegalStateException("bench")
    }

    fun run() {
        repeat(5000) { try { thrower(it) } catch (_: IllegalStateException) { sink++ } }  // calentamiento
        val n = 100_000
        val t0 = System.nanoTime()
        for (i in 0 until n) {
            try {
                thrower(i)
            } catch (_: IllegalStateException) {
                sink++
            }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.i("fixture-bench", "throw-catch n=$n ms=$ms sink=$sink")
    }
}
