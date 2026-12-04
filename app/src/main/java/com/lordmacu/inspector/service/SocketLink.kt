package com.lordmacu.inspector.service

import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.MessageSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/**
 * Lectura bloqueante del socket en un hilo propio con un búfer propio acotado (≤256 mensajes de ≤4 KiB cada uno, para
 * no pagar un relevo de hilos por mensaje; los grandes van sin búfer); el otro búfer es el del grabador, acotado por cantidad y por bytes. Si el grabador no da abasto, este hilo deja de leer el socket
 * (contrapresión) y el agente descarta y cuenta en su lado. Cancelar cierra el socket y destraba el read.
 */
class SocketLink(private val client: AgentSource) : AgentLink {
    override fun send(frame: ByteArray) = client.send(frame)
    override fun close() = client.close()
    override fun messages(): Flow<AgentMessage> = callbackFlow {
        val reader = launch(Dispatchers.IO) {
            val self = coroutineContext[Job]
            try {
                for (m in client.messages()) {
                    if (MessageSize.of(m) <= 4096 && trySend(m).isSuccess) continue  // vía rápida: hay hueco en el búfer
                    // Como trySendBlocking, pero el runBlocking es hijo de este lector: si se cancela el colector
                    // (por su Job padre), el envío suspendido se cancela. Con trySendBlocking no: su runBlocking no
                    // tiene padre y el canal no se cancela mientras el productor espera a este hijo (bloqueo mutuo).
                    val sent = runCatching { runBlocking(self ?: EmptyCoroutineContext) { send(m) } }.isSuccess
                    if (!sent) break
                }
                close()
            } catch (e: Throwable) {
                close(e)
            }
        }
        awaitClose { client.close(); reader.cancel() }
    }.buffer(256)
}
