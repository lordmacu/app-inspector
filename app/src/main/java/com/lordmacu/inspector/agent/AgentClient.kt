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
        var viaDaemon = false  // SELinux negó el connectto directo (MLS): seguir por el puente del daemon
        while (true) {
            val s = LocalSocket()
            try {
                val actual = if (viaDaemon) relayThroughDaemon(s) else try {
                    s.connect(LocalSocketAddress("inspector.$pid", LocalSocketAddress.Namespace.ABSTRACT))
                    s.peerCredentials.uid
                } catch (e: IOException) {
                    if (!isPermissionDenied(e)) throw e
                    viaDaemon = true
                    s.close()
                    continue
                }
                if (expectedUid != null) {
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

    /** Conecta [s] a inspectord y le pide `relay <pid>`; devuelve el uid del dueño del socket del agente (lo informa el daemon). */
    private fun relayThroughDaemon(s: LocalSocket): Int {
        s.connect(LocalSocketAddress("inspectord", LocalSocketAddress.Namespace.ABSTRACT))
        // Los nombres abstractos no tienen dueño: inspectord corre como root; otro uid es un impostor.
        if (s.peerCredentials.uid != 0) throw PeerMismatchException("inspectord impostor")
        s.outputStream.write("relay $pid\n".toByteArray()); s.outputStream.flush()
        // Byte a byte: tras la línea vienen ya los frames del agente y no deben quedar en un buffer ajeno.
        val line = StringBuilder()
        while (line.length < 128) {
            val b = s.inputStream.read()
            if (b < 0 || b == '\n'.code) break
            line.append(b.toChar())
        }
        return parseRelayReply(line.toString())
    }

    companion object {
        fun peerMatches(expected: Int, actual: Int) = expected == actual

        /** `ok <uid>` del daemon → uid; cualquier otra cosa (`err connect …` mientras el agente aún no abre su socket) es IOException. */
        fun parseRelayReply(line: String): Int =
            line.trim().takeIf { it.startsWith("ok ") }?.removePrefix("ok ")?.trim()?.toIntOrNull()
                ?: throw IOException("relay: $line")

        /** EACCES de SELinux (por errno en la causa, o por el mensaje si el errno no viene). */
        fun isPermissionDenied(e: Throwable): Boolean {
            var c: Throwable? = e
            while (c != null) {
                if (c is android.system.ErrnoException && c.errno == android.system.OsConstants.EACCES) return true
                if (c.message?.contains("Permission denied") == true || c.message?.contains("EACCES") == true) return true
                c = c.cause
            }
            return false
        }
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
