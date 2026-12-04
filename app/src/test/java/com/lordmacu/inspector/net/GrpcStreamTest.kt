package com.lordmacu.inspector.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Firestore Listen: stream gRPC largo, varios DATA de respuesta y trailer grpc-status. */
class GrpcStreamTest {
    private val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

    /** Mensaje protobuf mínimo: campo 1 (string). */
    private fun pb(s: String) = byteArrayOf(0x0a, s.length.toByte()) + s.toByteArray()
    private fun grpc(m: ByteArray) = byteArrayOf(0, 0, 0, 0, m.size.toByte()) + m

    private val m1 = pb("control-uno")
    private val m2 = pb("snapshot movie_111")
    private val m3 = pb("snapshot movie_222")
    private val m4 = pb("snapshot movie_333")

    private val reqHdr = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to "/google.firestore.v1.Firestore/Listen",
        ":authority" to "firestore.googleapis.com", "content-type" to "application/grpc"))
    private val respHdr = hpackLiterals(listOf(":status" to "200", "content-type" to "application/grpc"))
    private val trailer = hpackLiterals(listOf("grpc-status" to "0"))

    private fun client(end: Boolean) = cat(
        preface, h2Frame(4, 0, 0, ByteArray(0)),
        h2Frame(1, 4, 3, reqHdr),
        h2Frame(0, if (end) 1 else 0, 3, grpc(pb("listen-req"))),
    )

    // m1 + m2 en un frame, m3 partido entre dos frames, m4 en el último
    private val g3 = grpc(m3)
    private fun serverData() = cat(
        h2Frame(4, 0, 0, ByteArray(0)),
        h2Frame(1, 4, 3, respHdr),
        h2Frame(0, 0, 3, grpc(m1) + grpc(m2)),
        h2Frame(0, 0, 3, g3.copyOfRange(0, 4)),
        h2Frame(0, 0, 3, g3.copyOfRange(4, g3.size)),
        h2Frame(0, 0, 3, grpc(m4)),
    )

    private fun feed(vararg c: NetChunk): List<NetItem> {
        val a = ConnectionAssembler()
        return c.flatMap { a.feed(it) }
    }

    private fun check(e: HttpExchange) {
        val d = e.respDecoded!!
        for (s in listOf("control-uno", "movie_111", "movie_222", "movie_333")) assertTrue("falta $s en:\n$d", d.contains(s))
        assertEquals(4, d.split("--- mensaje ---").size)
    }

    @Test fun `stream gRPC con trailer y cliente half-closed acumula todos los mensajes`() {
        val items = feed(
            NetChunk(1, true, client(true), 1, true),
            NetChunk(1, false, serverData() + h2Frame(1, 5, 3, trailer), 2, true),
        )
        assertEquals(1, items.size)
        check(items[0] as HttpExchange)
    }

    @Test fun `trailer con END_STREAM y luego el cliente cierra con RST_STREAM`() {
        val items = feed(
            NetChunk(1, true, client(false), 1, true),
            NetChunk(1, false, serverData() + h2Frame(1, 5, 3, trailer), 2, true),
            NetChunk(1, true, h2Frame(3, 0, 3, byteArrayOf(0, 0, 0, 8)), 3, true),
        )
        assertEquals(1, items.size)
        check(items[0] as HttpExchange)
    }

    @Test fun `trailer del servidor con el cliente aun abierto emite sin esperar al cliente`() {
        val items = feed(
            NetChunk(1, true, client(false), 1, true),
            NetChunk(1, false, serverData() + h2Frame(1, 5, 3, trailer), 2, true),
        )
        assertEquals(1, items.size)
        check(items[0] as HttpExchange)
    }

    @Test fun `h2 normal con respuesta terminada y cliente abierto no se emite a mitad`() {
        val rq = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to "/x", ":authority" to "ex.com", "content-type" to "text/plain"))
        val rs = hpackLiterals(listOf(":status" to "200", "content-type" to "text/plain"))
        val a = ConnectionAssembler()
        val items = ArrayList<NetItem>()
        items += a.feed(NetChunk(1, true, cat(preface, h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 4, 3, rq), h2Frame(0, 0, 3, "a".toByteArray())), 1, true))
        items += a.feed(NetChunk(1, false, cat(h2Frame(1, 4, 3, rs), h2Frame(0, 1, 3, "ok".toByteArray())), 2, true))
        assertEquals(0, items.size)
        assertTrue((a.close(1).single() as HttpExchange).truncated)
    }

    @Test fun `stream sin terminar emite lo acumulado al cerrar`() {
        val a = ConnectionAssembler()
        val items = ArrayList<NetItem>()
        items += a.feed(NetChunk(1, true, client(false), 1, true))
        items += a.feed(NetChunk(1, false, serverData(), 2, true))
        assertEquals(0, items.size)
        items += a.close(1)
        val e = items.filterIsInstance<HttpExchange>().single()
        assertTrue(e.truncated)
        check(e)
    }

    @Test fun `flushOpenGrpc vuelca el gRPC abierto con todos los mensajes sin cerrarlo ni duplicar`() {
        val a = ConnectionAssembler()
        a.feed(NetChunk(1, true, client(false), 1, true))
        a.feed(NetChunk(1, false, serverData(), 2, true))
        val e = a.flushOpenGrpc().single() as HttpExchange
        assertTrue(e.truncated)
        check(e)
        assertEquals(1, a.flushOpenGrpc().size) // no destructivo: una nueva consulta (NetState nuevo) ve lo mismo, una sola vez
        val done = a.feed(NetChunk(1, false, h2Frame(1, 5, 3, trailer), 3, true)).single() as HttpExchange
        assertTrue(!done.truncated)
        assertEquals(0, a.flushOpenGrpc().size) // ya completado: no sale otra vez
    }

    @Test fun `flushOpenGrpc ignora h2 normal abierto y h1 a medio completar`() {
        val a = ConnectionAssembler()
        val rq = hpackLiterals(listOf(":method" to "POST", ":scheme" to "https", ":path" to "/x", ":authority" to "ex.com", "content-type" to "text/plain"))
        val rs = hpackLiterals(listOf(":status" to "200", "content-type" to "text/plain"))
        a.feed(NetChunk(1, true, cat(preface, h2Frame(4, 0, 0, ByteArray(0)), h2Frame(1, 4, 3, rq), h2Frame(0, 0, 3, "a".toByteArray())), 1, true))
        a.feed(NetChunk(1, false, cat(h2Frame(1, 4, 3, rs), h2Frame(0, 0, 3, "ok".toByteArray())), 2, true))
        a.feed(NetChunk(2, true, "POST /x HTTP/1.1\r\nHost: a\r\nContent-Length: 10\r\n\r\nabc".toByteArray(), 1, false))
        assertEquals(0, a.flushOpenGrpc().size)
    }
}
