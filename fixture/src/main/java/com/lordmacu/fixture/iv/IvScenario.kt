package com.lordmacu.fixture.iv

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Escenario de intervencion: metodos con valores conocidos + red local (HTTP/1.1 y h2) para reglas y puntos de parada. */
class IvScenario(private val seconds: Int = 30) {
    class Env(val server: MockWebServer, val client: HandshakeCertificates) {
        val port: Int get() = server.port
    }

    fun run() {
        if (!running.compareAndSet(false, true)) { Log.e(TAG, "intervene-error ya-en-marcha"); return }
        var env: Env? = null
        var netThread: Thread? = null
        try {
            val e = open().also { env = it }
            Log.i(TAG, "iv-net-port=${e.port}")
            val deadline = System.currentTimeMillis() + seconds * 1000L
            val ticks = AtomicInteger()
            val net1 = AtomicInteger(); val net2 = AtomicInteger(); val netErr = AtomicInteger()
            val handler = Handler(Looper.getMainLooper())
            val tickJob = object : Runnable {
                override fun run() {
                    Principal.tick(ticks.incrementAndGet())
                    if (System.currentTimeMillis() < deadline) handler.postDelayed(this, 1000)
                }
            }
            handler.post(tickJob)
            val nt = Thread({
                val c1 = client(e, listOf(Protocol.HTTP_1_1))
                val c2 = client(e, listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                while (System.currentTimeMillis() < deadline) {
                    try {
                        c1.connectionPool.evictAll()
                        val m1 = modo(get(c1, e.port, "/config").first)
                        Log.i(TAG, "iv-net modo=$m1"); if (m1 == "real") net1.incrementAndGet()
                    } catch (t: Throwable) {
                        netErr.incrementAndGet(); Log.w(TAG, "iv-net-fallo $t")
                    }
                    try {
                        c2.connectionPool.evictAll()
                        val (b2, p2) = get(c2, e.port, "/config2")
                        val m2 = modo(b2)
                        Log.i(TAG, "iv-net2 modo=$m2 proto=${if (p2 == Protocol.HTTP_2) "h2" else "http/1.1"}")
                        if (m2 == "real2") net2.incrementAndGet()
                    } catch (t: Throwable) {
                        netErr.incrementAndGet(); Log.w(TAG, "iv-net2-fallo $t")
                    }
                    try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                }
                for (c in listOf(c1, c2)) { c.connectionPool.evictAll(); c.dispatcher.executorService.shutdown() }
            }, "fx-iv-net").also { it.start() }
            netThread = nt
            while (System.currentTimeMillis() < deadline) {
                Log.i(TAG, line(Calculo.doble(21), Saludo.texto("fx"), Bandera.activa()))
                Thread.sleep(500)
            }
            nt.join(15000)
            // shortcut: exito = al menos un pedido sin alterar de cada ruta; si una regla los altera siempre, cuenta como error del escenario
            when {
                ticks.get() == 0 -> Log.e(TAG, "intervene-error sin-ticks")
                net1.get() == 0 || net2.get() == 0 -> Log.e(TAG, "intervene-error red net1=${net1.get()} net2=${net2.get()} err=${netErr.get()}")
                else -> Log.i(TAG, "intervene-done")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "intervene-error ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            netThread?.let { it.interrupt(); it.join(5000) }
            try { env?.server?.shutdown() } catch (_: java.io.IOException) { /* h2 ocioso */ }
            running.set(false)
        }
    }

    companion object {
        const val TAG = "fixture"
        private val running = AtomicBoolean(false)

        fun line(doble: Int, texto: String, activa: Boolean) = "iv doble=$doble texto=$texto activa=$activa"

        private fun modo(body: String) = Regex("\"modo\":\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: "?"

        /** Servidor TLS en puerto efimero con GET /config y /config2, HTTP/2 + HTTP/1.1. */
        fun open(): Env {
            val cert = HeldCertificate.Builder().commonName("localhost")
                .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
            val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val server = MockWebServer()
            server.useHttps(serverCerts.sslSocketFactory(), false)
            server.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/config" -> MockResponse().setBody("{\"modo\":\"real\"}")
                    "/config2" -> MockResponse().setBody("{\"modo\":\"real2\"}")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            return Env(server, clientCerts)
        }

        fun client(env: Env, protocols: List<Protocol>): OkHttpClient = OkHttpClient.Builder()
            .protocols(protocols)
            .sslSocketFactory(env.client.sslSocketFactory(), env.client.trustManager).build()

        fun get(c: OkHttpClient, port: Int, path: String): Pair<String, Protocol> =
            c.newCall(Request.Builder().url("https://127.0.0.1:$port$path").build()).execute()
                .use { it.body!!.string() to it.protocol }
    }
}
