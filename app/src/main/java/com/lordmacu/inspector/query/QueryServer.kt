package com.lordmacu.inspector.query

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Socket abstracto `@inspector.app` para consultas desde la PC (`InspectorCtl`). Solo uid 0 y el uid propio, comprobado con
 * SO_PEERCRED ANTES de leer; pedido de una línea acotada, tiempo por lectura acotado, y nunca se ejecuta un shell.
 */
class QueryServer(private val handlers: QueryHandlers, private val ownUid: Int) {
    @Volatile private var server: LocalServerSocket? = null
    private val active = AtomicInteger(0)

    /** false si no se pudo abrir el nombre (otro proceso lo ocupa o quedó tomado por una instancia anterior). */
    @Synchronized fun start(): Boolean {
        if (server != null) return true
        val s = try { LocalServerSocket(NAME) } catch (e: Exception) { Log.e("Inspector", "no pude abrir @$NAME", e); return false }
        server = s
        thread(isDaemon = true, name = "inspector-query") {
            while (true) {
                val c = try { s.accept() } catch (_: Exception) { break }
                if (!tryEnter()) {
                    runCatching { c.outputStream.write(QueryProtocol.err("ocupado: demasiadas consultas a la vez")); c.close() }
                    continue
                }
                thread(isDaemon = true, name = "inspector-query-conn") { try { serve(c) } finally { leave() } }
            }
        }
        return true
    }

    internal fun tryEnter(): Boolean {
        if (active.incrementAndGet() <= MAX_CONNECTIONS) return true
        active.decrementAndGet(); return false
    }

    internal fun leave() { active.decrementAndGet() }

    @Synchronized fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun serve(c: LocalSocket) = c.use {
        val uid = try { c.peerCredentials.uid } catch (_: Exception) { -1 }
        c.soTimeout = READ_TIMEOUT_MS
        handle(uid, c.inputStream, c.outputStream)
    }

    /** Atiende un pedido: [uid] ya viene del par (SO_PEERCRED); si no es 0 ni el propio se cierra sin leer ni responder. */
    internal fun handle(uid: Int, input: InputStream, out: OutputStream) {
        if (uid != 0 && uid != ownUid) return
        val reply = try {
            val line = readLine(input) ?: return
            when (val req = QueryProtocol.parse(line)) {
                null -> QueryProtocol.err("pedido no válido")
                is QueryRequest.Screen -> QueryProtocol.ok(handlers.screen(req.pkg))
                is QueryRequest.Exceptions -> QueryProtocol.ok(handlers.exceptions(req.pkg, req.session))
                is QueryRequest.Ui -> QueryProtocol.ok(handlers.ui(req.pkg))
                is QueryRequest.Snapshot -> QueryProtocol.ok(handlers.snapshot(req.pkg))
                is QueryRequest.Shot -> QueryProtocol.ok(handlers.shot(req.pkg, req.id))
                is QueryRequest.Launch -> QueryProtocol.ok(handlers.launch(req.pkg, req.trace))
                is QueryRequest.Sessions -> QueryProtocol.ok(handlers.sessions(req.pkg))
                is QueryRequest.MappingPut -> QueryProtocol.ok(handlers.mappingPut(req.pkg, req.version, input, req.bytes))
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
    }

    /** Lee hasta `\n` byte a byte (sin leer de más: tras la línea pueden venir datos del mapping); null si pasa del tope o se cierra. */
    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < QueryProtocol.MAX_LINE) {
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
