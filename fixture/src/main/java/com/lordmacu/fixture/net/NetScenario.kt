package com.lordmacu.fixture.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Escenario de red con valores conocidos: servidor TLS local autofirmado + clientes. */
class NetScenario(private val port: Int = 9443, private val udpPort: Int = 9999) {
    class Result(
        val hello: String, val echo: String, val ws: String,
        val legacy: String, val nio: String, val udp: String,
        val wsExt: String = "", val bigSize: Int = 0, val bigSha: String = "",
        val bigMs: Long = 0, val bigUp: String = "",
    )

    fun run(): Result {
        val cert = HeldCertificate.Builder()
            .commonName("localhost")
            .addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1")
            .build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()

        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/hello" -> MockResponse().setBody("{\"msg\":\"hola-http1\"}")
                "/echo" -> {
                    val b = Buffer()
                    GzipSink(b).buffer().use { it.writeUtf8("{\"echo\":42}") }
                    MockResponse().setHeader("Content-Encoding", "gzip").setBody(b)
                }
                "/legacy" -> MockResponse().setBody("legacy-ok")
                "/nio" -> MockResponse().setBody("nio-ok")
                "/big" -> MockResponse().setBody(Buffer().writeUtf8(BIG_UNIT.repeat(BIG_SIZE / BIG_UNIT.length)))
                "/bigup" -> MockResponse().setBody("bigup=${request.bodySize}")
                    .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_END)
                "/ws" -> MockResponse().setHeader("Sec-WebSocket-Extensions", "permessage-deflate").withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        webSocket.send("pong-ws")
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), port)
        try {
            val base = "https://127.0.0.1:$port"
            val h1 = OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
                .build()
            val h2 = OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
                .build()

            val hello = h1.newCall(Request.Builder().url("$base/hello").build()).execute().use { it.body!!.string() }
            val echo = h2.newCall(
                Request.Builder().url("$base/echo")
                    .post("{\"n\":42}".toRequestBody("application/json".toMediaType())).build()
            ).execute().use { it.body!!.string() }

            val wsGot = ArrayList<String>()
            val wsExt = arrayOfNulls<String>(1)
            val latch = CountDownLatch(2)
            val wsClient = h1.newBuilder().minWebSocketMessageToCompress(0).build()
            val ws = wsClient.newWebSocket(Request.Builder().url("$base/ws").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    wsExt[0] = response.header("Sec-WebSocket-Extensions")
                    webSocket.send("ping-ws")
                    webSocket.send("ping-ws")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    synchronized(wsGot) { wsGot.add(text) }
                    latch.countDown()
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    System.err.println("fixture ws-error: $t")
                    while (latch.count > 0) latch.countDown()
                }
            })
            val wsOk = latch.await(10, TimeUnit.SECONDS)
            ws.close(1000, null)
            val wsRes = synchronized(wsGot) { if (wsOk && wsGot.size == 2 && wsGot.all { it == "pong-ws" }) "pong-ws" else "" }

            val bigT0 = System.nanoTime()
            val big = h1.newCall(Request.Builder().url("$base/big").build()).execute().use { it.body!!.bytes() }
            val bigMs = (System.nanoTime() - bigT0) / 1_000_000
            val bigSha = java.security.MessageDigest.getInstance("SHA-256").digest(big)
                .joinToString("") { "%02x".format(it) }
            val bigUp = bigUpload(clientCerts.sslSocketFactory(), port, big)

            val conn = URL("$base/legacy").openConnection() as HttpsURLConnection
            conn.sslSocketFactory = clientCerts.sslSocketFactory()
            val legacy = try { conn.inputStream.bufferedReader().readText() } finally { conn.disconnect() }

            val nio = runBlocking {
                val c = HttpClient(CIO) {
                    engine { https { trustManager = clientCerts.trustManager } }
                }
                try { c.get("$base/nio").bodyAsText() } finally { c.close() }
            }

            val udp = udpRoundTrip()
            for (c in listOf(h1, h2)) {
                c.connectionPool.evictAll()
                c.dispatcher.executorService.shutdown()
            }
            return Result(hello, echo, wsRes, legacy, nio, udp, wsExt[0] ?: "", big.size, bigSha, bigMs, bigUp)
        } finally {
            try { server.shutdown() } catch (_: java.io.IOException) { /* conexiones h2 ociosas */ }
        }
    }

    companion object {
        const val BIG_UNIT = "0123456789abcdef"
        const val BIG_SIZE = 1024 * 1024
    }

    /**
     * POST /bigup de 1 MiB por un socket TLS crudo en UN SOLO write() (OkHttp/Okio escriben de a 8 KiB): el agente
     * tiene que recortar ese evento a su tope (64 KiB) con marca de truncado. Devuelve la linea de estado + el cuerpo.
     */
    private fun bigUpload(factory: javax.net.ssl.SSLSocketFactory, port: Int, body: ByteArray): String {
        (factory.createSocket("127.0.0.1", port) as javax.net.ssl.SSLSocket).use { s ->
            s.soTimeout = 15000
            val head = "POST /bigup HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            s.outputStream.write(head.toByteArray() + body)
            s.outputStream.flush()
            val resp = s.inputStream.readBytes().toString(Charsets.UTF_8)
            val status = resp.substringBefore("\r\n")
            val payload = resp.substringAfter("\r\n\r\n", "")
            return "$status $payload"
        }
    }

    private fun udpRoundTrip(): String {
        val lo = InetAddress.getByName("127.0.0.1")
        val rx = DatagramSocket(udpPort, lo)
        rx.soTimeout = 5000
        try {
            DatagramSocket().use {
                val data = "udp-hola".toByteArray()
                it.send(DatagramPacket(data, data.size, lo, udpPort))
            }
            val p = DatagramPacket(ByteArray(64), 64)
            rx.receive(p)
            return String(p.data, 0, p.length)
        } finally {
            rx.close()
        }
    }
}
