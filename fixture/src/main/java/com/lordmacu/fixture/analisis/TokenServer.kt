package com.lordmacu.fixture.analisis

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.net.InetAddress

/** HTTPS/1.1 local con Content-Encoding gzip: /token y /token2 devuelven JSON con valor conocido. */
class TokenServer(private val requestedPort: Int = 0) {
    /** Puerto real (efímero si se pidió 0); válido tras start(). */
    val port: Int get() = server.port

    private val cert = HeldCertificate.Builder().commonName("localhost")
        .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
    private val server = MockWebServer()
    private val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()

    fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/token" -> gz("{\"token\":\"$TOKEN\"}")
                "/token2" -> gz("{\"token\":\"$TOKEN2\"}")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), requestedPort)
    }

    private fun gz(s: String): MockResponse {
        val b = Buffer()
        GzipSink(b).buffer().use { it.writeUtf8(s) }
        return MockResponse().setHeader("Content-Encoding", "gzip").setBody(b)
    }

    /** GET https://127.0.0.1:<puerto><path>; OkHttp descomprime el gzip. */
    fun get(path: String): String {
        val c = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1))
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build()
        try {
            return c.newCall(Request.Builder().url("https://127.0.0.1:$port$path").build())
                .execute().use { it.body!!.string() }
        } finally {
            c.connectionPool.evictAll(); c.dispatcher.executorService.shutdown()
        }
    }

    fun shutdown() { try { server.shutdown() } catch (_: java.io.IOException) { } }

    companion object {
        const val TOKEN = "fx-red-5521"
        const val TOKEN2 = "fx-red-6642"
    }
}
