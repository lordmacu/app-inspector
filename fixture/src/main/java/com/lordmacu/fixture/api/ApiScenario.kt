package com.lordmacu.fixture.api

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress

/** Escenario api: valores conocidos para CLASS_METHODS / CALL; hilo fx-api 120 s con tic y GET /hello. */
object ApiScenario {
    fun run(port: Int = 9444, seconds: Int = 120) {
        Contador.INSTANCIA.valor = 10
        // Carga las clases que consultan CLASS_METHODS / CALL: GetLoadedClasses solo ve las ya cargadas.
        arrayOf(Config::class.java, Calculadora::class.java, Falla::class.java, Lento::class.java, Hilo::class.java).forEach { Log.i("fixture", "api-cls ${it.name}") }
        Log.i("fixture", "api-modo ${Config.MODO}")  // inicializa Config: un literal de clase solo la carga y sus estáticos saldrían ilegibles
        Log.i("fixture", "api-ready")
        val cert = HeldCertificate.Builder().commonName("localhost")
            .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("{\"msg\":\"hola-http1\"}")
        }
        server.start(InetAddress.getByName("127.0.0.1"), port)
        Thread({
            val client = OkHttpClient.Builder().sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build()
            try {
                for (n in 1..seconds) {
                    Log.i("fixture", "api tic=${Reloj.tic(n)}")
                    if (n % 2 == 1) {
                        val body = client.newCall(Request.Builder().url("https://127.0.0.1:$port/hello").build())
                            .execute().use { it.body!!.string() }
                        Log.i("fixture", "api net=$body")
                    }
                    Thread.sleep(1000)
                }
            } catch (t: Throwable) {
                Log.e("fixture", "api-error", t)
            } finally {
                server.shutdown()
            }
        }, "fx-api").start()
    }
}
