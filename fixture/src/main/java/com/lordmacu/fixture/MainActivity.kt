package com.lordmacu.fixture

import android.app.Activity
import android.util.Log
import android.widget.TextView
import com.lordmacu.fixture.events.EventScenario
import com.lordmacu.fixture.flow.ByteProbe
import com.lordmacu.fixture.flow.Pipeline
import com.lordmacu.fixture.flow.Steps
import com.lordmacu.fixture.net.NetScenario

class MainActivity : Activity() {
    private lateinit var tv: TextView

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        tv = TextView(this)
        setContentView(tv)
    }

    override fun onResume() {
        super.onResume()
        val r = Pipeline.run("hola")
        tv.text = r
        Log.i("fixture", "result=$r")
        Log.i("fixture", "bytes=" + ByteProbe.run())
        maybeRunScenario()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeRunScenario()
    }

    private fun maybeRunScenario() {
        val sc = intent?.getStringExtra("scenario") ?: return
        val key = System.identityHashCode(intent)
        synchronized(MainActivity::class.java) {
            if (lastIntentKey == key) return
            lastIntentKey = key
        }
        if (sc == "api") { com.lordmacu.fixture.api.ApiScenario.run(); return }
        if (sc == "crypto-ops") { Thread({ com.lordmacu.fixture.crypto.CryptoScenario.run { Log.i("fixture", it) } }, "fx-crypto").start(); return }
        if (sc == "firma") { com.lordmacu.fixture.firma.Firma.alArrancar(); return }  // tanda 2 B: digests al arrancar para capture diff; gateado para no poluir otros escenarios (p.ej. crypto-ops hookea MessageDigest.digest)
        if (sc == "analysis" || sc == "analysis-b") {
            startActivity(android.content.Intent(this, com.lordmacu.fixture.analisis.AnalisisActivity::class.java)
                .putExtra("auto", intent.getBooleanExtra("auto", false)).putExtra("b", sc == "analysis-b"))
            return
        }
        if (sc == "screens") {
            startActivity(android.content.Intent(this, com.lordmacu.fixture.screens.ViewsActivity::class.java)
                .putExtra("auto", intent.getBooleanExtra("auto", false)))
            return
        }
        if (sc == "intervene") {
            val secs = intent.getIntExtra("seconds", 30)
            Thread({ com.lordmacu.fixture.iv.IvScenario(secs).run() }, "fx-iv").start()
            return
        }
        if (sc == "estado") { val n = intent.getIntExtra("n", 10_000); Thread({ com.lordmacu.fixture.estado.EstadoScenario.run(n) { Log.i("fixture", it) } }, "fx-estado").start(); return }
        if (sc == "estado-contenedores") { Thread({ com.lordmacu.fixture.estado.EstadoScenario.runContenedores { Log.i("fixture", it) } }, "fx-estado-cont").start(); return }
        if (sc == "estado-nativo") { Thread({ com.lordmacu.fixture.estado.EstadoNativo.run { Log.i("fixture", it) } }, "fx-estado-nativo").start(); return }
        if (sc == "colision") { val n = intent.getIntExtra("n", 20); Thread({ com.lordmacu.fixture.colision.ColisionScenario.correr(n) { Log.i("fixture", it) } }, "fx-colision").start(); return }
        if (sc == "estado-retorno") { val n = intent.getIntExtra("n", 20); Thread({ com.lordmacu.fixture.estado.RetornoScenario.correr(n) { Log.i("fixture", it) } }, "fx-estado-ret").start(); return }
        if (sc == "dexmem") { Thread({ try { com.lordmacu.fixture.dexmem.DexMemScenario.run(applicationContext) { Log.i("fixture", it) } } catch (t: Throwable) { Log.e("fixture", "dexmem-error", t) } }, "fx-dexmem").start(); return }
        if (com.lordmacu.fixture.mem.MemScenario.run(sc) { Log.i("fixture", it) }) return
        run {
            Thread {
                try {
                    if (sc == "net" || sc == "all") {
                        val t0 = System.nanoTime()
                        val n = NetScenario().run()
                        val totalMs = (System.nanoTime() - t0) / 1_000_000
                        Log.i("fixture-net", "hello=${n.hello} echo=${n.echo} ws=${n.ws} legacy=${n.legacy} nio=${n.nio} udp=${n.udp}")
                        Log.i("fixture-net", "ws-ext=${n.wsExt}")
                        Log.i("fixture-net", "big size=${n.bigSize} sha256=${n.bigSha}")
                        Log.i("fixture-net", "bigup=${n.bigUp}")
                        Log.i("fixture-net", "tiempos total-ms=$totalMs big-ms=${n.bigMs}")
                        if (n.ws.isEmpty()) Log.e("fixture-net", "ws-error: sin respuesta pong-ws x2")
                    }
                    if (sc == "events" || sc == "all") EventScenario(this).run()
                    if (sc == "retrace") com.lordmacu.fixture.extra.Validador.probar()
                    if (sc == "bench") com.lordmacu.fixture.events.Bench.run()
                    if (sc == "tracebench") {  // sobrecarga de grabar con traza: 20 000 vueltas de Steps.* (demo de la fase 4)
                        val t0 = System.nanoTime()
                        repeat(20_000) { Steps.render(Steps.transform(Steps.parse("hola"), 3)) }
                        Log.i("fixture-bench", "trace n=20000 ms=${(System.nanoTime() - t0) / 1_000_000}")
                    }
                    if (sc == "native") System.loadLibrary("cronet_fx")
                } catch (t: Throwable) {
                    Log.e("fixture", "scenario-error", t)
                }
                Log.i("fixture", "scenario-done $sc")
            }.start()
        }
    }

    companion object {
        @Volatile private var lastIntentKey = 0
    }
}
