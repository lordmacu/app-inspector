package com.lordmacu.fixture.analisis

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Cuatro ramas tras el toque (más Lento en el hilo principal); la variante B suma Cadena.extra() y GET /token2. */
object AnalisisScenario {
    val STEPS = listOf("lento", "handler", "executor", "hilo", "red")
    val STEPS_B = STEPS + listOf("extra", "token2")
    const val PORT = 9444

    /** Tras Lento.calcular() (lo hace AlTocar en el hilo principal). Loguea analysis[-b]-done al terminar. */
    fun ramas(b: Boolean, port: Int = PORT) {
        val latch = CountDownLatch(4)
        val ht = HandlerThread("fx-handler").also { it.start() }
        Handler(ht.looper).post { try { Cadena.a(Origen.token()) } finally { latch.countDown() } }
        val ex = Executors.newSingleThreadExecutor()
        ex.submit { try { Cadena.a(Origen.token()) } finally { latch.countDown() } }
        Thread({
            try { Cadena.a(Origen.token()); if (b) Cadena.extra() } finally { latch.countDown() }
        }, "fx-hilo").start()
        Thread({
            val srv = TokenServer(port)
            try {
                srv.start()
                val body = srv.get("/token")
                Cadena.usar(Regex("\"token\":\"([^\"]*)\"").find(body)!!.groupValues[1])
                if (b) srv.get("/token2")
            } catch (t: Throwable) {
                Log.e("fixture", "analysis-error", t)
            } finally { srv.shutdown(); latch.countDown() }
        }, "fx-red").start()
        Thread {
            latch.await(30, TimeUnit.SECONDS)
            ht.quitSafely(); ex.shutdown()
            Log.i("fixture", if (b) "analysis-b-done" else "analysis-done")
        }.start()
    }
}
