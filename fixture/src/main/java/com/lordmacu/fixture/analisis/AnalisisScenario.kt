package com.lordmacu.fixture.analisis

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Cuatro ramas tras el toque (más Lento en el hilo principal); la variante B suma Cadena.extra() y GET /token2. */
object AnalisisScenario {
    val STEPS = listOf("lento", "handler", "executor", "hilo", "red")
    val STEPS_B = STEPS + listOf("extra", "token2")
    private val corriendo = AtomicBoolean(false)
    private val tokenRx = Regex("\"token\":\"([^\"]*)\"")

    /** Tras Lento.calcular() (lo hace AlTocar en el hilo principal). Loguea analysis[-b]-done solo si todo salió bien. */
    fun ramas(b: Boolean) {
        if (!corriendo.compareAndSet(false, true)) { Log.w("fixture", "analysis-ignorado: ya corre"); return }
        val tag = if (b) "analysis-b" else "analysis"
        val latch = CountDownLatch(4)
        val error = AtomicReference<String?>(null)
        val main = Handler(Looper.getMainLooper())
        val ht = HandlerThread("fx-handler").also { it.start() }
        Handler(ht.looper).post { try { Cadena.a(Origen.token()) } finally { latch.countDown() } }
        val ex = Executors.newSingleThreadExecutor()
        ex.submit { try { Cadena.a(Origen.token()) } finally { latch.countDown() } }
        Thread({
            try { Cadena.a(Origen.token()); if (b) Cadena.extra() } finally { latch.countDown() }
        }, "fx-hilo").start()
        Thread({
            var srv: TokenServer? = null
            try {
                srv = TokenServer()
                srv.start()
                for (path in if (b) listOf("/token", "/token2") else listOf("/token")) {
                    val t = tokenRx.find(srv.get(path))!!.groupValues[1]
                    // el valor de red llega a la UI: hilo principal -> Cadena.usar -> Pantalla.mostrar
                    main.post { Cadena.usar(t); Pantalla.mostrar(t) }
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, "red: $t")
            } finally { srv?.shutdown(); latch.countDown() }
        }, "fx-red").start()
        Thread {
            val ok = latch.await(30, TimeUnit.SECONDS)
            if (!ok) error.compareAndSet(null, "tiempo agotado")
            // los post a main ya están en cola; este último los alcanza antes de loguear
            val fin = CountDownLatch(1)
            main.post { fin.countDown() }
            fin.await(5, TimeUnit.SECONDS)
            ht.quitSafely(); ex.shutdown()
            val e = error.get()
            if (e == null) Log.i("fixture", "$tag-done") else Log.e("fixture", "$tag-error $e")
            corriendo.set(false)
        }.start()
    }
}
