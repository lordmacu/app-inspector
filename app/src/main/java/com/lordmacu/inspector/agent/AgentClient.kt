package com.lordmacu.inspector.agent

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.FrameReader
import com.lordmacu.inspector.wire.WireDecoder
import java.io.BufferedInputStream
import java.io.IOException

/** Fino a propósito: la lógica vive en FrameReader/WireDecoder (testeables en JVM). */
class AgentClient(private val pid: Int) {
    private var socket: LocalSocket? = null

    fun connect(timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress("inspector.$pid", LocalSocketAddress.Namespace.ABSTRACT))
                socket = s
                return
            } catch (e: IOException) {
                s.close()
                if (System.currentTimeMillis() >= deadline) throw e
                Thread.sleep(200)
            }
        }
    }

    @Synchronized fun send(frame: ByteArray) {
        val out = checkNotNull(socket) { "no conectado" }.outputStream
        out.write(frame); out.flush()
    }

    fun messages(): Sequence<AgentMessage> {
        val reader = FrameReader(BufferedInputStream(checkNotNull(socket) { "no conectado" }.inputStream))
        return generateSequence { reader.next()?.let(WireDecoder::decode) }
    }

    // shutdownInput destraba un read() bloqueado en otro hilo (close solo no lo hace si la app no manda nada).
    fun close() { socket?.let { runCatching { it.shutdownInput() }; it.close() }; socket = null }
}
