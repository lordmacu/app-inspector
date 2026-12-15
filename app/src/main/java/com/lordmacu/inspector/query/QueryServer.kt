package com.lordmacu.inspector.query

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Socket abstracto `@inspector.app` para consultas desde la PC (`InspectorCtl`). Solo uid 0, 2000 (adb shell) y el uid propio, comprobado con
 * SO_PEERCRED ANTES de leer; pedido de una línea acotada, tiempo por lectura acotado, y nunca se ejecuta un shell.
 */
class QueryServer(private val handlers: QueryHandlers, private val ownUid: Int, private val retryMs: Long = 500) {
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var stopped = false
    private var loop: Thread? = null
    private val active = AtomicInteger(0)

    /**
     * Abre @inspector.app en un hilo y reintenta cada [retryMs] mientras otro lo tenga (instancia o proceso anterior que aún
     * muere); [onBusy] se llama una vez tras ~5 s de fallos seguidos. Si `accept` falla, cierra y vuelve a abrir el nombre.
     */
    @Synchronized fun start(onBusy: () -> Unit = {}) {
        if (loop != null) return
        stopped = false
        loop = thread(isDaemon = true, name = "inspector-query") { run(onBusy) { LocalServerSocket(NAME) } }
    }

    /** Bucle de abrir/aceptar; [open] separado para probarlo en la JVM. */
    internal fun run(onBusy: () -> Unit, open: () -> LocalServerSocket) {
        var fails = 0
        while (!stopped) {
            val s = try { open() } catch (e: Exception) {
                if (++fails == BUSY_AFTER) { Log.e("Inspector", "no pude abrir @$NAME", e); runCatching(onBusy) }
                try { Thread.sleep(retryMs) } catch (_: InterruptedException) { }
                continue
            }
            synchronized(this) { if (stopped) { runCatching { s.close() }; return }; server = s }
            if (fails > 0) Log.i("Inspector", "@$NAME abierto tras $fails intentos ocupado")
            fails = 0
            while (true) {
                val c = try { s.accept() } catch (_: Exception) { break }
                if (!tryEnter()) {
                    runCatching { c.outputStream.write(QueryProtocol.err("ocupado: demasiadas consultas a la vez")); c.close() }
                    continue
                }
                thread(isDaemon = true, name = "inspector-query-conn") { try { serve(c) } finally { leave() } }
            }
            synchronized(this) { if (server === s) { runCatching { s.close() }; server = null } }
            if (!stopped) try { Thread.sleep(retryMs) } catch (_: InterruptedException) { }  // accept falló solo: sin bucle apretado
        }
    }

    internal fun tryEnter(): Boolean {
        if (active.incrementAndGet() <= MAX_CONNECTIONS) return true
        active.decrementAndGet(); return false
    }

    internal fun leave() { active.decrementAndGet() }

    @Synchronized fun stop() {
        stopped = true
        server?.let { s ->
            // close() no despierta un accept() bloqueado: el hilo retendría el socket y el nombre abstracto seguiría tomado.
            runCatching { android.system.Os.shutdown(s.fileDescriptor, android.system.OsConstants.SHUT_RDWR) }
            runCatching { s.close() }
        }
        server = null; loop = null
    }

    private fun serve(c: LocalSocket) = c.use {
        val uid = try { c.peerCredentials.uid } catch (_: Exception) { -1 }
        c.soTimeout = READ_TIMEOUT_MS
        handle(uid, c.inputStream, c.outputStream)
    }

    /** Atiende un pedido: [uid] ya viene del par (SO_PEERCRED); si no es 0, 2000 ni el propio se cierra sin leer ni responder. */
    internal fun handle(uid: Int, input: InputStream, out: OutputStream) {
        if (uid != 0 && uid != 2000 && uid != ownUid) return  // 2000 = adb shell (la PC)
        val reply = try {
            val line = readLine(input) ?: return
            if (line.length >= QueryProtocol.MAX_LINE_LEGACY && line.substringBefore(' ') !in QueryProtocol.NEW_COMMANDS) {
                runCatching { out.write(QueryProtocol.err("pedido demasiado largo (máx. ${QueryProtocol.MAX_LINE_LEGACY})")); out.flush() }
                return
            }
            when (val req = QueryProtocol.parse(line)) {
                null -> QueryProtocol.err("pedido no válido")
                is QueryRequest.Screen -> QueryProtocol.ok(handlers.screen(req.pkg))
                is QueryRequest.Exceptions -> QueryProtocol.ok(handlers.exceptions(req.pkg, req.session))
                is QueryRequest.Summary -> QueryProtocol.ok(handlers.summary(req.pkg, req.session))
                is QueryRequest.Follow -> QueryProtocol.ok(handlers.follow(req.pkg, req.session, req.hash, req.method))
                is QueryRequest.FindValue -> QueryProtocol.ok(handlers.findValue(req.pkg, req.session, req.text, req.ignoreCase))
                is QueryRequest.Profile -> QueryProtocol.ok(handlers.profile(req.pkg, req.session, req.tid, req.top, req.appOnly))
                is QueryRequest.Jank -> QueryProtocol.ok(handlers.jank(req.pkg, req.session))
                is QueryRequest.Taps -> QueryProtocol.ok(handlers.taps(req.pkg, req.session))
                is QueryRequest.Tap -> QueryProtocol.ok(handlers.tap(req.pkg, req.session, req.index))
                is QueryRequest.UiTap -> QueryProtocol.ok(handlers.uiTap(req.pkg, req.viewId, req.id, req.long))
                is QueryRequest.UiSwipe -> QueryProtocol.ok(handlers.uiSwipe(req))
                is QueryRequest.UiInput -> QueryProtocol.ok(handlers.uiInput(req.pkg, req.viewId, req.text, req.key))
                is QueryRequest.Ui -> QueryProtocol.ok(handlers.ui(req.pkg))
                is QueryRequest.Snapshot -> QueryProtocol.ok(handlers.snapshot(req.pkg))
                is QueryRequest.Shot -> QueryProtocol.ok(handlers.shot(req.pkg, req.id))
                is QueryRequest.Launch -> QueryProtocol.ok(handlers.launch(req.pkg, req.trace, req.traceMain, req.nativeTls, req.memCap, req.late, req.procs, req.webviewDbg))
                is QueryRequest.Reconnect -> QueryProtocol.ok(handlers.reconnect(req.pkg, req.pid))
                is QueryRequest.Sessions -> QueryProtocol.ok(handlers.sessions(req.pkg))
                is QueryRequest.MethodsLive -> QueryProtocol.ok(handlers.methodsLive(req.pkg, req.after, req.limit))
                is QueryRequest.TraceSet -> QueryProtocol.ok(handlers.traceSet(req))
                is QueryRequest.Prefs -> QueryProtocol.ok(handlers.prefs(req.pkg, req.name))
                is QueryRequest.ReadFile -> QueryProtocol.ok(handlers.readFile(req.pkg, req.path, req.offset, req.len, req.enc))
                is QueryRequest.Sqlite -> QueryProtocol.ok(handlers.sqlite(req.pkg, req.db, req.query, req.max))
                is QueryRequest.Apps -> QueryProtocol.ok(handlers.apps(ownUid))
                is QueryRequest.AllowCall -> QueryProtocol.ok(handlers.allowCall(req.pkg, req.on, fromPc = uid != ownUid))
                is QueryRequest.SetEnabled -> QueryProtocol.ok(handlers.setEnabled(req.pkg, req.on, fromPc = uid != ownUid))
                is QueryRequest.AnalysisPerf -> QueryProtocol.ok(handlers.analysisPerf())
                is QueryRequest.Invalid -> QueryProtocol.err(req.message)
                is QueryRequest.MemoryQuery -> QueryProtocol.ok(handlers.memory(req))
                is QueryRequest.ApiQuery -> QueryProtocol.ok(handlers.api(req))
                is QueryRequest.Bp -> QueryProtocol.ok(handlers.bp(req))
                is QueryRequest.Rule -> QueryProtocol.ok(handlers.rule(req))
                is QueryRequest.NetRule -> QueryProtocol.ok(handlers.netRule(req, input))
                is QueryRequest.StateQuery -> QueryProtocol.ok(handlers.state(req))
                is QueryRequest.Iv -> QueryProtocol.ok(handlers.iv(req, fromPc = uid != ownUid))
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
    internal fun readLine(i: InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (buf.size() < QueryProtocol.MAX_LINE) {  // tope en bytes; la línea viaja en UTF-8
            val b = i.read()
            if (b < 0) return null
            if (b == '\n'.code) return buf.toString(Charsets.UTF_8)
            buf.write(b)
        }
        return null
    }

    companion object {
        const val NAME = "inspector.app"
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_CONNECTIONS = 4
        private const val BUSY_AFTER = 10  // ~5 s ocupado con reintentos de 500 ms: ya no es la carrera de un reinicio
    }
}
