package com.lordmacu.inspector.query

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Socket abstracto `@inspector.app` para consultas desde la PC (`InspectorCtl`). Solo uid 0 y el uid propio, comprobado con
 * SO_PEERCRED ANTES de leer; pedido de una línea acotada, tiempo por lectura acotado, y nunca se ejecuta un shell.
 */
class QueryServer(private val handlers: QueryHandlers, private val ownUid: Int) {
    @Volatile private var server: LocalServerSocket? = null
    private val active = AtomicInteger(0)

    @Synchronized fun start() {
        if (server != null) return
        val s = try { LocalServerSocket(NAME) } catch (e: Exception) { Log.e("Inspector", "no pude abrir @$NAME", e); return }
        server = s
        thread(isDaemon = true, name = "inspector-query") {
            while (true) {
                val c = try { s.accept() } catch (_: Exception) { break }
                if (active.incrementAndGet() > MAX_CONNECTIONS) { active.decrementAndGet(); runCatching { c.close() }; continue }
                thread(isDaemon = true, name = "inspector-query-conn") { try { serve(c) } finally { active.decrementAndGet() } }
            }
        }
    }

    @Synchronized fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun serve(c: LocalSocket): Unit = c.use {
        val uid = try { c.peerCredentials.uid } catch (_: Exception) { -1 }
        if (uid != 0 && uid != ownUid) return  // sin leer ni responder
        c.soTimeout = READ_TIMEOUT_MS
        val out = c.outputStream
        val reply = try {
            val line = readLine(c.inputStream) ?: return
            when (val req = QueryProtocol.parse(line)) {
                null -> QueryProtocol.err("pedido no válido")
                is QueryRequest.Screen -> QueryProtocol.ok(handlers.screen(req.pkg))
                is QueryRequest.Ui -> QueryProtocol.ok(handlers.ui(req.pkg))
                is QueryRequest.Launch -> QueryProtocol.ok(handlers.launch(req.pkg, req.trace))
                is QueryRequest.MappingPut -> QueryProtocol.ok(handlers.mappingPut(req.pkg, req.version, c.inputStream, req.bytes))
            }
        } catch (e: QueryException) {
            QueryProtocol.err(e.message ?: "error")
        } catch (e: java.net.SocketTimeoutException) {
            QueryProtocol.err("tiempo de espera agotado")
        } catch (e: Throwable) {
            Log.e("Inspector", "consulta", e)
            QueryProtocol.err("error interno: ${e.javaClass.simpleName}")
        }
        runCatching { out.write(reply); out.flush() }
        Unit
    }

    /** Lee hasta `\n` byte a byte (sin leer de más: tras la línea pueden venir datos del mapping); null si pasa del tope o se cierra. */
    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length <= QueryProtocol.MAX_LINE) {
            val b = i.read()
            if (b < 0) return null
            if (b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
        return null
    }

    companion object {
        const val NAME = "inspector.app"
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_CONNECTIONS = 4
    }
}
