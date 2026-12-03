package com.lordmacu.inspector.agent

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.FrameReader
import com.lordmacu.inspector.wire.WireDecoder
import java.io.BufferedInputStream
import java.io.IOException

/** Fuente bloqueante de mensajes del agente (el socket en el dispositivo; un falso en los tests). */
interface AgentSource {
    fun send(frame: ByteArray)
    fun messages(): Sequence<AgentMessage>
    fun close()
}

class PeerMismatchException(msg: String) : IOException(msg)

/** Fino a propósito: la lógica vive en FrameReader/WireDecoder (testeables en JVM). */
class AgentClient(private val pid: Int, private val expectedUid: Int? = null, private val pkg: String = "?") : AgentSource {
    private var socket: LocalSocket? = null

    fun connect(timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress("inspector.$pid", LocalSocketAddress.Namespace.ABSTRACT))
                if (expectedUid != null) {
                    val actual = s.peerCredentials.uid
                    if (!peerMatches(expectedUid, actual)) {
                        s.close()
                        // Sin reintento: otra app tomó el nombre; reintentar no lo arregla.
                        throw PeerMismatchException("el socket @inspector.$pid no pertenece a $pkg (uid $actual, esperado $expectedUid)")
                    }
                }
                socket = s
                return
            } catch (e: PeerMismatchException) {
                throw e
            } catch (e: IOException) {
                s.close()
                if (System.currentTimeMillis() >= deadline) throw e
                Thread.sleep(200)
            }
        }
    }

    companion object {
        fun peerMatches(expected: Int, actual: Int) = expected == actual
    }

    @Synchronized override fun send(frame: ByteArray) {
        val out = checkNotNull(socket) { "no conectado" }.outputStream
        out.write(frame); out.flush()
    }

    override fun messages(): Sequence<AgentMessage> {
        val reader = FrameReader(BufferedInputStream(checkNotNull(socket) { "no conectado" }.inputStream))
        return generateSequence { reader.next()?.let(WireDecoder::decode) }
    }

    // shutdownInput destraba un read() bloqueado en otro hilo (close solo no lo hace si la app no manda nada).
    override fun close() { socket?.let { runCatching { it.shutdownInput() }; it.close() }; socket = null }
}
