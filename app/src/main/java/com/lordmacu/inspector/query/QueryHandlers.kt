package com.lordmacu.inspector.query

import android.content.Context
import com.lordmacu.inspector.analysis.JankDetector
import com.lordmacu.inspector.analysis.JankReport
import com.lordmacu.inspector.analysis.Profile
import com.lordmacu.inspector.analysis.ProfileJson
import com.lordmacu.inspector.analysis.ProfileStore
import com.lordmacu.inspector.analysis.Profiler
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Retrace
import com.lordmacu.inspector.wire.WireValue
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.service.InspectorConnection
import com.lordmacu.inspector.service.InspectorService
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.store.FirstReturnCapException
import com.lordmacu.inspector.store.ObjectQueries
import com.lordmacu.inspector.store.SessionDeletedException
import com.lordmacu.inspector.store.SessionStores
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.screenFullName
import com.lordmacu.inspector.store.SnapshotStore
import com.lordmacu.inspector.ui.inspect.ScreenshotTaker
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import com.lordmacu.inspector.ui.inspect.UiTree
import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.state.NativeSpec
import com.lordmacu.inspector.state.StateConfig
import com.lordmacu.inspector.state.StateConfigStore
import com.lordmacu.inspector.state.StateQueries
import com.lordmacu.inspector.state.StateWatch
import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.state.FromView
import com.lordmacu.inspector.api.ApiException
import com.lordmacu.inspector.api.ApiJson
import com.lordmacu.inspector.api.ApiRepo
import com.lordmacu.inspector.api.JsonArgs
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetLimits
import com.lordmacu.inspector.store.TraceQuery
import com.lordmacu.inspector.store.TraceSearch
import com.lordmacu.inspector.ui.bubble.NetEntry
import com.lordmacu.inspector.ui.bubble.NetState
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.memory.MemoryJson
import com.lordmacu.inspector.memory.NativeMem
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.store.MemoryStore
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CapturePlanner
import com.lordmacu.inspector.capture.CaptureRepo
import com.lordmacu.inspector.memory.TextTarget
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import com.lordmacu.inspector.intervene.BreakpointSpec
import com.lordmacu.inspector.intervene.InterventionException
import com.lordmacu.inspector.intervene.InterventionJson
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.MethodResolver
import com.lordmacu.inspector.intervene.MethodRow
import com.lordmacu.inspector.intervene.NetRuleSpec
import com.lordmacu.inspector.intervene.ResolvedMethod
import com.lordmacu.inspector.intervene.ValueRuleSpec
import com.lordmacu.inspector.store.InterventionStore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream

/** Error con mensaje para el usuario (en español); el servidor lo manda como `err <mensaje>`. */
class QueryException(message: String) : RuntimeException(message)

open class QueryHandlers(
    private val context: Context,
    private val droppedMarks: () -> Long = { 0L },
    private val screenshotter: () -> ScreenshotTaker? = { null },
    private val uiActions: () -> com.lordmacu.inspector.ui.inspect.UiAction? = { null },
    private val snapshotter: () -> UiSnapshotter?,
) {
    private fun service(): InspectorService =
        InspectorConnection.service.value ?: throw QueryException("el servicio del Inspector no está activo: abre la app Inspector")

    /** Retención de red (pins + reglas de captura por URL), persistida por app. */
    private val netKeep by lazy { NetKeep(File(context.filesDir, "netkeep")) }

    /** Leer-modificar-guardar de las configuraciones de estado y captura (QueryServer atiende cada conexión en su hilo). */
    private val cfgLock = Any()

    open fun ui(pkg: String): ByteArray {
        val snap = (snapshotter() ?: throw QueryException("el servicio de accesibilidad no está listo")).take(pkg)
            ?: throw QueryException("la app $pkg no está en pantalla")
        return UiTree.toJson(snap).toByteArray()
    }

    /** Toca el centro del bounds de un nodo del árbol `ui` (por viewId o id; [long] = toque mantenido). Requiere «Permitir intervenir» de la app. */
    open fun uiTap(pkg: String, viewId: String?, id: Int?, long: Boolean = false): ByteArray {
        requireIntervene(pkg)
        val ui = uiActions() ?: throw QueryException("el servicio de accesibilidad no está listo")
        return try { ui.tap(pkg, viewId, id, long) } catch (e: com.lordmacu.inspector.ui.inspect.UiActionException) { throw QueryException(e.message ?: "no se pudo tocar") }
    }

    /** Desliza (swipe/scroll) por nodo+dirección o por coordenadas. Requiere «Permitir intervenir» de la app. */
    open fun uiSwipe(req: QueryRequest.UiSwipe): ByteArray {
        requireIntervene(req.pkg)
        val ui = uiActions() ?: throw QueryException("el servicio de accesibilidad no está listo")
        return try {
            if (req.dir != null) ui.swipe(req.pkg, req.viewId, req.id, req.dir, req.frac, req.durMs.toLong())
            else ui.swipeXY(req.pkg, req.fromX, req.fromY, req.toX, req.toY, req.durMs.toLong())
        } catch (e: com.lordmacu.inspector.ui.inspect.UiActionException) { throw QueryException(e.message ?: "no se pudo deslizar") }
    }

    /** Escribe texto en un campo y/o ejecuta una tecla/acción global. Requiere «Permitir intervenir» de la app. */
    open fun uiInput(pkg: String, viewId: String?, text: String?, key: String?): ByteArray {
        requireIntervene(pkg)
        val ui = uiActions() ?: throw QueryException("el servicio de accesibilidad no está listo")
        return try { ui.input(pkg, viewId, text, key) } catch (e: com.lordmacu.inspector.ui.inspect.UiActionException) { throw QueryException(e.message ?: "no se pudo escribir") }
    }

    /** Puerta «Permitir intervenir» (por app, apagada por defecto); tocar/escribir cambia el estado de la app. */
    private fun requireIntervene(pkg: String) {
        val on = runBlocking { com.lordmacu.inspector.store.InspectorSettings.getInstance(context).intervene(pkg).first() }
        if (!on) throw QueryException("$pkg no tiene «Permitir intervenir»: enciéndelo con inspector_permission {permission:intervene, on:true}")
    }

    /** Árbol + PNG de la app, guardados en la sesión que graba. `{"id","ts","screen","png":<bytes>,"truncated","nodes":[…]}`. */
    open fun snapshot(pkg: String): ByteArray {
        val svc = service()
        val live = svc.live.value[pkg]
        val store = svc.storeFor(pkg)
        val info = try {
            runBlocking { SnapshotStore.capture(store, pkg, live, snapshotter(), screenshotter()) }
        } catch (e: IllegalStateException) { throw QueryException(e.message ?: "no se pudo tomar la instantánea") }
        val id = info.id
        val (snap, file) = SnapshotStore.load(store, id)
        return ("{\"id\":$id,\"ts\":${info.ts},\"screen\":${Json.quote(info.screen)},\"png\":${file.length()},\"screenW\":${snap.screenW},\"screenH\":${snap.screenH},\"truncated\":${snap.truncated},${info.note?.let { "\"note\":${Json.quote(it)}," } ?: ""}\"nodes\":" +
            UiTree.toJson(snap).substringAfter("\"nodes\":")).toByteArray()
    }

    /** Bytes del PNG de una instantánea: `files/` de la app no se baja con `adb pull`, así que va por el socket. */
    open fun shot(pkg: String, id: Long): ByteArray {
        if (pkg !in SessionStores.knownPackages(context)) throw QueryException("no hay sesiones de $pkg")
        val store = service().storeFor(pkg)
        val file = runCatching { SnapshotStore.load(store, id).second }.getOrNull()?.takeIf { it.isFile }
            ?: throw QueryException("no existe la instantánea $id de $pkg")
        return file.readBytes()
    }

    open fun screen(pkg: String): ByteArray {
        val svc = service()
        val live = svc.live.value[pkg]?.takeIf { it.sessionId > 0 }
        if (live == null && pkg !in SessionStores.knownPackages(context)) throw QueryException("no hay sesiones de $pkg")
        val store = svc.storeFor(pkg)
        // sesión viva con id válido, o la última guardada (p. ej. entrada STARTING/FAILED sin sesión)
        val info = store.sessions().let { all -> live?.let { l -> all.firstOrNull { it.id == l.sessionId } } ?: all.firstOrNull() }
            ?: throw QueryException("no hay sesiones de $pkg")
        // mapping de la versión de la sesión (no de la instalada) y la misma regla de nombres que la burbuja
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        fun span(s: ScreenSpan) =
            "\"kind\":${Json.quote(s.kind.name.lowercase())},\"name\":${Json.quote(s.name)},\"realName\":${Json.quote(screenFullName(s, names))}"
        val sb = StringBuilder("{\"pkg\":").append(Json.quote(pkg)).append(",\"sessionId\":").append(info.id)
        sb.append(",\"droppedMarks\":").append(droppedMarks())
        sb.append(",\"current\":[").append(store.openScreens(info.id).joinToString(",") { "{${span(it)},\"since\":${it.startTs}}" })
        sb.append("],\"spans\":[").append(store.screens(info.id, 30).joinToString(",") {
            "{${span(it)},\"start\":${it.startTs},\"end\":${it.endTs ?: "null"}}"
        })
        sb.append("],\"taps\":[").append(store.recentTaps(info.id, 10).joinToString(",") {
            "{\"ts\":${it.ts},\"kind\":${Json.quote(if (it.kind == 2) "longclick" else "click")},\"cls\":${Json.quote(it.cls)}," +
                "\"viewId\":${Json.quote(it.viewId)},\"text\":${Json.quote(it.text)},\"bounds\":${Json.quote(it.bounds)},\"traceSeq\":${it.traceSeq}}"
        }).append("]}")
        return sb.toString().toByteArray()
    }

    /** Sesión pedida (o la viva / la última guardada si [session] es null) y su store. */
    private fun resolveSession(svc: InspectorService, pkg: String, session: Long?): Pair<com.lordmacu.inspector.store.SessionStore, com.lordmacu.inspector.store.SessionInfo> {
        if (pkg !in SessionStores.knownPackages(context) && svc.live.value[pkg] == null) throw QueryException("no hay sesiones de $pkg")
        val store = svc.storeFor(pkg)
        val all = store.sessions()
        val info = (if (session != null) all.firstOrNull { it.id == session }
            else svc.live.value[pkg]?.takeIf { it.sessionId > 0 }?.let { l -> all.firstOrNull { it.id == l.sessionId } } ?: all.firstOrNull())
            ?: throw QueryException(if (session != null) "no existe la sesión $session de $pkg" else "no hay sesiones de $pkg")
        return store to info
    }

    /** Excepciones de la sesión (throw/catch) con clase y frame reales según el mapping; las últimas [MAX_EXC]. */
    open fun exceptions(pkg: String, session: Long?): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val real: Deobfuscator? = runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull()
        val defs = store.hookDefs(info.id)
        val rows = ArrayDeque<String>()
        var after = 0L
        while (true) {
            val page = store.hooks(info.id, after, 500, "exception")
            if (page.isEmpty()) break
            for (r in page) {
                after = r.seq
                val v = r.hook.values
                val rawCls = (v.getOrNull(0) as? WireValue.Str)?.text ?: "?"
                val msg = (v.getOrNull(1) as? WireValue.Str)?.text
                val method = (v.getOrNull(2) as? WireValue.Str)?.text ?: "?"
                val line = (v.getOrNull(3) as? WireValue.IntV)?.v ?: -1
                val kind = if (defs[r.hook.hookId]?.name?.endsWith("catch") == true) "catch" else "throw"
                val cls = if (real == null) rawCls else real.realClass("L" + rawCls.replace('.', '/') + ";").removePrefix("L").removeSuffix(";").replace('/', '.')
                val pc = (v.getOrNull(4) as? WireValue.IntV)?.v ?: -1
                val frames = Retrace.format(Retrace.fromHook(real, method, line, pc))
                if (rows.size >= MAX_EXC) rows.removeFirst()
                rows.addLast(
                    "{\"ts\":${r.hook.ts},\"kind\":${Json.quote(kind)},\"cls\":${Json.quote(cls)},\"message\":${msg?.let { Json.quote(it) } ?: "null"}," +
                        "\"frames\":[${frames.joinToString(",") { Json.quote(it) }}],\"raw\":${Json.quote(if (line <= 0 && pc >= 0) "$method@pc$pc" else "$method:$line")},\"pc\":$pc}",
                )
            }
        }
        return rows.joinToString(",", "{\"sessionId\":${info.id},\"exceptions\":[", "]}").toByteArray()
    }

    /** Resumen barato (solo lectura): meta y conteos de la sesión, hilos, red (total + por estado + top hosts) y excepciones (total + por clase). */
    open fun summary(pkg: String, session: Long?): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val threads = store.threads(info.id)
        val byStatus = sortedMapOf<Int, Int>()
        val byHost = HashMap<String, Int>()
        for ((_, e) in netExchanges(store, info.id, pkg)) {
            byStatus.merge(e.status, 1, Int::plus)
            val host = runCatching { java.net.URI(e.url).host }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (host != null) byHost.merge(host, 1, Int::plus)
        }
        var excCount = 0
        val byExc = HashMap<String, Int>()
        var after = 0L
        while (true) {
            val page = store.hooks(info.id, after, 500, "exception")
            if (page.isEmpty()) break
            for (r in page) {
                after = r.seq
                excCount++
                byExc.merge((r.hook.values.getOrNull(0) as? WireValue.Str)?.text ?: "?", 1, Int::plus)
            }
        }
        fun top(m: Map<String, Int>, n: Int) = m.entries.sortedByDescending { it.value }.take(n)
            .joinToString(",", "{", "}") { "${Json.quote(it.key)}:${it.value}" }
        val dur = (info.endedAt ?: System.currentTimeMillis()) - info.startedAt
        return ("{\"sessionId\":${info.id},\"pid\":${info.pid},\"versionName\":${Json.quote(info.versionName)}," +
            "\"startedAt\":${info.startedAt},\"endedAt\":${info.endedAt ?: "null"},\"durationMs\":$dur,\"live\":${info.endedAt == null}," +
            "\"events\":${info.eventCount},\"hooks\":${info.hookCount},\"dropped\":${info.dropped}," +
            "\"threads\":{\"count\":${threads.size},\"names\":[${threads.values.sorted().take(30).joinToString(",") { Json.quote(it) }}]}," +
            "\"net\":{\"requests\":${byStatus.values.sum()},\"byStatus\":{${byStatus.entries.joinToString(",") { "\"${it.key}\":${it.value}" }}},\"topHosts\":${top(byHost, 10)}}," +
            "\"exceptions\":{\"count\":$excCount,\"byClass\":${top(byExc, 10)}}}").toByteArray()
    }

    /** Métodos distintos vistos en la sesión viva (o la última) desde el cursor [after] (rowid), en orden de descubrimiento, hasta [limit]. */
    open fun methodsLive(pkg: String, after: Long, limit: Int): ByteArray {
        val (store, info) = resolveSession(service(), pkg, null)
        return methodsLiveJson(store, info, after, limit)
    }

    /** Nombres crudos del agente: en apps ofuscadas son los reales. Pagina con next→after. */
    fun methodsLiveJson(store: com.lordmacu.inspector.store.SessionStore, info: com.lordmacu.inspector.store.SessionInfo, after: Long, limit: Int): ByteArray {
        val rows = store.methodsSince(info.id, after, limit)
        val live = info.endedAt == null
        val sb = StringBuilder("{\"sessionId\":${info.id},\"live\":$live,\"next\":${rows.lastOrNull()?.first ?: after},\"methods\":[")
        rows.forEachIndexed { i, (rid, m) ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":$rid,\"class\":${Json.quote(m.classSig)},\"name\":${Json.quote(m.name)},\"sig\":${Json.quote(m.sig)}}")
        }
        sb.append(']')
        if (after == 0L && rows.isEmpty() && live)
            sb.append(",\"hint\":\"Sin métodos aún: enciende la traza en vivo (trace-set <pkg> --on), toca algo y apágala (trace-set <pkg> --off) antes de leer.\"")
        sb.append('}')
        return sb.toString().toByteArray()
    }

    /** Traza en vivo de una sesión: on/off (time-box) y/o filtros include/exclude. Fire-and-forget: devuelve lo enviado. */
    open fun traceSet(req: QueryRequest.TraceSet): ByteArray =
        traceSend(service().rpc(req.pkg) ?: throw QueryException("sin conexión con el agente de ${req.pkg}: lánzala de nuevo con app-launch"), req)

    internal val TRACE_SEND_TIMEOUT_MS = 5_000L

    /** Manda los comandos de traza por [rpc] (seam de prueba). Fire-and-forget; una desconexión del agente se traduce a QueryException, no a error interno. */
    internal fun traceSend(rpc: AgentRpc, req: QueryRequest.TraceSet, timeoutMs: Long = TRACE_SEND_TIMEOUT_MS): ByteArray {
        // AgentRpc no tiene timeout propio y la escritura al socket es BLOQUEANTE: withTimeout no la corta (withContext espera a
        // que termine), así que un agente que no lee colgaba el hilo del handler igual. Se manda en un hilo aparte y el handler
        // espera [timeoutMs]; si vence, el que queda colgado es ese hilo (hasta que se cierre el socket), no el del handler.
        val f = java.util.concurrent.CompletableFuture.runAsync({
            runBlocking {
                req.on?.let { if (it) rpc.traceStart() else rpc.traceStop() }
                if (req.include.isNotEmpty() || req.exclude.isNotEmpty()) rpc.traceFilters(req.include, req.exclude)
            }
        }) { r -> Thread(r, "trace-send").apply { isDaemon = true }.start() }
        try {
            f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw QueryException("el agente de ${req.pkg} no respondió en ${timeoutMs} ms: lánzala de nuevo con app-launch")
        } catch (e: java.util.concurrent.ExecutionException) {
            val c = e.cause
            if (c is MemoryException) throw QueryException((c.message ?: "la app se desconectó") + ": lánzala de nuevo con app-launch")
            throw c ?: e
        }
        val sb = StringBuilder("{\"pkg\":${Json.quote(req.pkg)}")
        req.on?.let { sb.append(",\"on\":$it") }
        sb.append(",\"include\":[").append(req.include.joinToString(",") { Json.quote(it) }).append(']')
        sb.append(",\"exclude\":[").append(req.exclude.joinToString(",") { Json.quote(it) }).append("],\"sent\":true}")
        return sb.toString().toByteArray()
    }

    /** Apariciones de un objeto (por hash o por el primer retorno de un método) en toda la sesión: las primeras [MAX_FOLLOW]. */
    open fun follow(pkg: String, session: Long?, hash: Int?, method: String?): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        return followJson(store, info.id, names, hash, method)
    }

    /** Toques (clic/clic largo de Views) y cambios de pantalla de la sesión; estos últimos con `kind` = `screen` (ancla aproximada). */
    open fun taps(pkg: String, session: Long?): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        return tapsJson(store, info.id, names)
    }

    internal fun tapsJson(store: com.lordmacu.inspector.store.SessionStore, sessionId: Long, names: NameResolver): ByteArray {
        val taps = runBlocking { com.lordmacu.inspector.analysis.TapQueries.taps(store, sessionId) }
        return taps.joinToString(",", "{\"taps\":[", "]}") { t ->
            val kind = when (t.kind) { com.lordmacu.inspector.analysis.TapKind.CLICK -> "click"; com.lordmacu.inspector.analysis.TapKind.LONG_CLICK -> "longclick"; else -> "screen" }
            "{\"index\":${t.index},\"kind\":\"$kind\",\"ts\":${t.ts},\"text\":${t.text?.let { Json.quote(it) } ?: "null"},\"viewId\":${t.viewId?.let { Json.quote(it) } ?: "null"}," +
                "\"listener\":${t.listener?.let { Json.quote(names.dotted(it)) } ?: "null"},\"screen\":${t.screen?.let { Json.quote(names.dotted(it)) } ?: "null"}}"
        }.toByteArray()
    }

    /** Hilos que corrieron tras el toque [index] (principal y disparados por Handler/Executor/Thread/corrutina) y los hilos solo concurrentes. */
    open fun tap(pkg: String, session: Long?, index: Int): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        return tapJson(store, info.id, index, names)
    }

    internal fun tapJson(store: com.lordmacu.inspector.store.SessionStore, sessionId: Long, index: Int, names: NameResolver, timeoutMs: Long = FOLLOW_TIMEOUT_MS): ByteArray {
        val d = try {
            runBlocking { withTimeoutOrNull(timeoutMs) { com.lordmacu.inspector.analysis.TapQueries.run(store, sessionId, index, names) } }
        } catch (e: SessionDeletedException) {
            throw QueryException("la sesión $sessionId ya no existe")
        } catch (e: com.lordmacu.inspector.analysis.IndexFailedException) {
            throw QueryException("no se pudo indexar la sesión $sessionId: ${e.message}")
        } catch (e: NoSuchElementException) {
            throw QueryException(e.message ?: "no existe el toque $index")
        } ?: throw QueryException("la sesión $sessionId sigue indexándose: vuelve a intentarlo en un momento")
        val threads = d.threads.joinToString(",") { t ->
            "{\"tid\":${t.tid},\"name\":${Json.quote(t.name)},\"via\":${t.via?.let { Json.quote(it) } ?: "null"},\"hop\":${t.hop},\"methods\":[" +
                t.methods.joinToString(",") { m -> "{\"name\":${Json.quote(m.name)},\"calls\":${m.calls},\"totalNs\":${m.totalNs}}" } + "]}"
        }
        val others = d.others.joinToString(",") { "{\"tid\":${it.tid},\"name\":${Json.quote(it.name)},\"events\":${it.events}}" }
        return ("{\"tap\":${d.tap.index},\"approximate\":${d.run.approximate},\"truncated\":${d.truncated},\"threads\":[$threads],\"others\":[$others]}").toByteArray()
    }

    /** Dónde apareció [text]: origen (primera aparición como retorno/gancho/red/captura) y recorrido posterior. */
    open fun findValue(pkg: String, session: Long?, text: String, ignoreCase: Boolean): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        return findValueJson(store, info.id, names, text, ignoreCase)
    }

    internal fun findValueJson(store: com.lordmacu.inspector.store.SessionStore, sessionId: Long, names: NameResolver, text: String, ignoreCase: Boolean, timeoutMs: Long = FOLLOW_TIMEOUT_MS): ByteArray {
        val r = try {
            runBlocking { withTimeoutOrNull(timeoutMs) { com.lordmacu.inspector.analysis.ValueOrigin.find(store, sessionId, text, names, !ignoreCase) } }
        } catch (e: SessionDeletedException) {
            throw QueryException("la sesión $sessionId ya no existe")
        } catch (e: com.lordmacu.inspector.analysis.IndexFailedException) {
            throw QueryException("no se pudo indexar la sesión $sessionId: ${e.message}")
        } ?: throw QueryException("la sesión $sessionId sigue indexándose: vuelve a intentarlo en un momento")
        fun hit(h: com.lordmacu.inspector.analysis.ValueHit?) = if (h == null) "null" else
            "{\"ts\":${h.ts},\"src\":${h.src},\"seq\":${h.seq},\"role\":${h.role},\"tid\":${h.tid},\"label\":${Json.quote(h.label)},\"value\":${Json.quote(h.value)}}"
        return ("{\"query\":${Json.quote(r.query)},\"first\":${hit(r.first)},\"origin\":${hit(r.origin)},\"outsideTrace\":${r.outsideTrace}," +
            "\"path\":[${r.path.joinToString(",") { hit(it) }}],\"total\":${r.total},\"truncated\":${r.truncated}" +
            (if (r.cryptoArg) ",\"cryptoArg\":true" else "") + "}").toByteArray()
    }

    /**
     * Cuerpo de `follow` sobre una sesión concreta (separado para probarlo sin servicio). `truncated` = hay más apariciones que
     * las [MAX_FOLLOW] listadas.
     */
    internal fun followJson(store: com.lordmacu.inspector.store.SessionStore, sessionId: Long, names: NameResolver, hash: Int?, method: String?, timeoutMs: Long = FOLLOW_TIMEOUT_MS): ByteArray {
        val done = try {
            runBlocking { withTimeoutOrNull(timeoutMs) { store.ensureIndexed(sessionId, store.maxSeq(sessionId, "events")); true } }
        } catch (e: SessionDeletedException) {
            throw QueryException("la sesión $sessionId ya no existe")
        }
        if (done == null) throw QueryException("la sesión $sessionId sigue indexándose: vuelve a intentarlo en un momento")
        val obj = if (method != null) try {
            ObjectQueries.firstReturnOf(store, sessionId, method, names)
                ?: throw QueryException("no se encontró un retorno de objeto de $method en la sesión $sessionId")
        } catch (e: FirstReturnCapException) {
            throw QueryException("se revisaron ${e.scanned} retornos de $method sin objeto: usa follow <sesión> <hash>")
        } else null
        val h = hash ?: obj!!.hash
        val sig = obj?.classSig
        val sum = ObjectQueries.summary(store, sessionId, h, sig, names)
        val occ = ObjectQueries.occurrences(store, sessionId, h, sig, Long.MIN_VALUE, MAX_FOLLOW, names)
        return ("{\"sessionId\":$sessionId,\"class\":${Json.quote(names.cls(sum.classSig))},\"hash\":$h,\"count\":${sum.count},\"truncated\":${sum.count > occ.size},\"screens\":[${sum.screens.joinToString(",") { Json.quote(it) }}]," +
            "\"occurrences\":[${occ.joinToString(",") { "{\"ts\":${it.ts},\"src\":${it.src},\"seq\":${it.seq},\"role\":${it.role},\"label\":${Json.quote(it.label)}}" }}]}").toByteArray()
    }

    /** Perfil (tiempos por método y árbol de llamadas) de la sesión pedida; ver [analyzeSession]. */
    open fun profile(pkg: String, session: Long?, tid: Int?, top: Int, appOnly: Boolean = false): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        val (p, rep) = analyzeSession(store, info, tid)
        return ProfileJson.profile(p, store.methods(info.id), store.threads(info.id), names, top, listOfNotNull(ProfileJson.warning(p), rep.warning).joinToString(". ").ifEmpty { null }, pkg, appOnly)
    }

    /** Tirones del hilo principal (`Hello.pid` = su tid) de la sesión pedida. */
    open fun jank(pkg: String, session: Long?): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        val (_, rep) = analyzeSession(store, info, null)
        return ProfileJson.jank(info.pid, rep.janks, store.methods(info.id), names, rep.warning)
    }

    /**
     * Cerrada y sin filtro: el perfil guardado, o se calcula y se guarda la primera vez (`prof_done`). Viva (o con `--tid`):
     * se calcula a pedido y no se guarda. Usa el indexador de la sesión (el del store, no uno propio) para los traspasos `msg`.
     */
    internal fun analyzeSession(store: com.lordmacu.inspector.store.SessionStore, info: com.lordmacu.inspector.store.SessionInfo, tid: Int?, timeoutMs: Long = FOLLOW_TIMEOUT_MS): Pair<Profile, JankReport> {
        val closed = info.endedAt != null
        if (!closed || tid != null) return compute(store, info, tid, timeoutMs)
        fun saved() = ProfileStore.load(store, info.id)?.let { (p, j) -> p to JankReport(j, "perfil guardado: sin marcas de apertura ni marcos descartados") }
        saved()?.let { return it }
        // el cálculo (con su timeout) va FUERA del candado: otra consulta de la misma sesión no espera por él
        val r = compute(store, info, null, timeoutMs)
        val lock = saveLocks.getOrPut(info.id) { Any() }
        try {
            // solo el guardado va bajo el candado y solo una vez (prof_done): quien llega tarde descarta lo suyo y usa lo guardado
            synchronized(lock) {
                saved()?.let { return it }
                ProfileStore.save(store, info.id, r.first, r.second.janks)
            }
        } finally {
            saveLocks.remove(info.id, lock)
        }
        return r
    }

    private val saveLocks = java.util.concurrent.ConcurrentHashMap<Long, Any>()

    private fun compute(store: com.lordmacu.inspector.store.SessionStore, info: com.lordmacu.inspector.store.SessionInfo, tid: Int?, timeoutMs: Long): Pair<Profile, JankReport> {
        val closed = info.endedAt != null
        val r = try {
            runBlocking {
                withTimeoutOrNull(timeoutMs) {
                    // viva: solo los ganchos (traspasos); cerrada: todo, para que el indexador cierre las ejecuciones abiertas
                    if (closed) store.analysisIndexer(info.id).ensureIndexed() else store.analysisIndexer(info.id).ensureIndexed(uptoEventSeq = 0)
                    val p = Profiler.forSession(store, info.id, tid = tid, mainTid = info.pid)
                    p to JankDetector.analyze(info.pid, p.frames, ProfileStore.msgRuns(store, info.id))
                }
            }
        } catch (e: SessionDeletedException) {
            throw QueryException("la sesión ${info.id} ya no existe")
        } catch (e: com.lordmacu.inspector.analysis.IndexFailedException) {
            throw QueryException("no se pudo indexar la sesión ${info.id}: ${e.message}")
        } ?: throw QueryException("la sesión ${info.id} sigue procesándose: vuelve a intentarlo en un momento")
        return r
    }

    /**
     * Lee exactamente [bytes] a un temporal y solo con el archivo completo lo guarda: un corte a medias no pisa el mapping
     * bueno y el candado del MappingStore no espera a la red.
     */
    open fun mappingPut(pkg: String, version: String, input: InputStream, bytes: Long): ByteArray {
        val svc = service()
        val tmp = File.createTempFile("map", ".tmp", context.cacheDir)
        try {
            var left = bytes
            val buf = ByteArray(64 * 1024)
            tmp.outputStream().use { out ->
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw QueryException("mapping incompleto: llegaron ${bytes - left} de $bytes bytes")
                    out.write(buf, 0, n); left -= n
                }
            }
            val classes = try { tmp.inputStream().use { svc.saveMapping(pkg, version, it, QueryProtocol.MAX_MAPPING_BYTES) } }
            catch (e: IllegalArgumentException) { throw QueryException("mapping rechazado: ${e.message}") }
            return "{\"pkg\":${Json.quote(pkg)},\"version\":${Json.quote(version)},\"classes\":$classes}".toByteArray()
        } finally {
            tmp.delete()
        }
    }

    /** Apps conocidas (habilitadas, con permiso de llamar o vivas) + uid del Inspector, que la PC compara con `adb shell stat`. */
    open fun apps(inspectorUid: Int): ByteArray {
        val settings = com.lordmacu.inspector.store.InspectorSettings.getInstance(context)
        val (enabled, allow) = runBlocking { settings.enabledApps.first() to settings.allowCallApps() }
        val live = InspectorConnection.service.value?.live?.value.orEmpty()
        val pm = context.packageManager
        val rows = (enabled + allow + live.keys).sorted().joinToString(",") { p ->
            val l = live[p]
            val v = runCatching { pm.getPackageInfo(p, 0).versionName }.getOrNull()
            "{\"pkg\":${Json.quote(p)},\"enabled\":${p in enabled},\"live\":${l != null},\"pid\":${l?.pid ?: 0}," +
                "\"versionName\":${v?.let { Json.quote(it) } ?: "null"},\"allowCall\":${p in allow}," +
                "\"intervene\":${runBlocking { settings.intervene(p).first() }}}"
        }
        return "{\"inspectorUid\":$inspectorUid,\"apps\":[$rows]}".toByteArray()
    }

    /** Solo cambia el ajuste (también desde la PC, sin confirmar en el teléfono); con `on` y la app abierta hay que relanzarla para que el agente lo lea. */
    open fun allowCall(pkg: String, on: Boolean, fromPc: Boolean = false): ByteArray {
        val settings = com.lordmacu.inspector.store.InspectorSettings.getInstance(context)
        // solo apps que existen: si no, cualquier nombre con forma válida ensuciaría el almacén
        val known = pkg.length <= 255 && (runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess ||
            pkg in SessionStores.knownPackages(context) ||
            runBlocking { pkg in settings.enabledApps.first() || (!on && pkg in settings.allowCallApps()) })  // apagar uno ya guardado siempre se puede
        if (!known) throw QueryException("app no instalada: $pkg")
        runBlocking { GrantGates.get(context).set(pkg, GrantKind.CALL, on, fromPc) }
        val live = InspectorConnection.service.value?.live?.value?.get(pkg) != null
        return "{\"relaunch\":${on && live}}".toByteArray()
    }

    /** Habilita/deshabilita la app en el Inspector (gate `enabled`) desde la PC, sin el toque en el teléfono. setEnabled escribe DataStore y enabled-apps.txt, así el daemon lo ve al instante. */
    open fun setEnabled(pkg: String, on: Boolean, fromPc: Boolean = false): ByteArray {
        val settings = com.lordmacu.inspector.store.InspectorSettings.getInstance(context)
        // al habilitar, solo apps instaladas; al deshabilitar, basta que ya esté guardada (apagar siempre se puede)
        val known = pkg.length <= 255 && (runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess ||
            (!on && runBlocking { pkg in settings.enabledApps.first() }))
        if (!known) throw QueryException("app no instalada: $pkg")
        runBlocking { settings.setEnabled(pkg, on) }
        return "{\"enabled\":$on}".toByteArray()
    }

    /** Solo lectura, con root vía el daemon (que solo sirve apps habilitadas y solo dentro de su data dir). */
    open fun prefs(pkg: String, name: String?): ByteArray =
        com.lordmacu.inspector.daemon.DaemonClient().prefs(pkg, name).getOrElse { throw QueryException(daemonErr(it)) }.toByteArray()

    open fun readFile(pkg: String, path: String, offset: Long, len: Int, enc: String): ByteArray {
        val r = com.lordmacu.inspector.daemon.DaemonClient().fread(pkg, path, offset, len).getOrElse { throw QueryException(daemonErr(it)) }
        val raw = java.util.Base64.getDecoder().decode(r.substringAfter(' ', ""))
        val total = r.substringBefore(' ').toLong()
        // en text no se parte un carácter UTF-8 al final: len lo dice y el siguiente trozo (offset + len) lo trae entero
        val n = if (enc == "text" && offset + raw.size < total) com.lordmacu.inspector.util.TextCut.utf8End(raw, 0, raw.size) else raw.size
        val bytes = if (n == raw.size) raw else raw.copyOf(n)
        return ("{\"pkg\":${Json.quote(pkg)},\"path\":${Json.quote(path)},\"offset\":$offset,\"len\":${bytes.size},\"total\":$total,\"enc\":${Json.quote(enc)}," +
            "\"data\":${Json.quote(com.lordmacu.inspector.daemon.DataDirReader.encode(bytes, enc))}}").toByteArray()
    }

    /** SQL de solo lectura sobre una BD del data dir (SQLite de Android en el daemon, sin bajar la BD). */
    open fun sqlite(pkg: String, db: String, query: String, max: Int): ByteArray =
        com.lordmacu.inspector.daemon.DaemonClient().sqlexec(pkg, db, query, max).getOrElse { throw QueryException(daemonErr(it)) }.toByteArray()

    private fun daemonErr(e: Throwable, pkg: String? = null): String = when (val m = e.message?.removePrefix("err ")?.trim()) {
        "not-enabled" -> "la app no está habilitada en el Inspector"
        "not-installed" -> "la app no está instalada"
        "no-file" -> "no existe ese archivo dentro del data dir (o la ruta sale de él)"
        "not-app-uid" -> "esa app corre con un uid de sistema: no se lee su memoria por pid"
        "bad-args" -> "argumentos inválidos para el daemon (pid 1..4194304, dirección hex, largo 1..65536)"
        // los tokens viven en la memoria de inspectord (no se pueden validar contra otra app tras un reinicio): visto en el Redmi
        "unknown-token" -> "ese token no es de una vigilancia viva de esta app (ya se detuvo, o inspectord se reinició y la perdió; su archivo se borra solo en 30 min): arma otra con inspector_native_hwbp_watch"
        "no-pid" -> "ese pid no existe"
        "pid-not-app" -> "ese pid no es de ${pkg ?: "la app"}"
        "pid-changed" -> "el proceso cambió mientras se leía; reintenta"
        "unreadable" -> "rango no legible en ese proceso (fuera de una región legible o la lectura falló)"
        "bad-pattern" -> "patrón inválido: hex en pares de dígitos (1..256 bytes)"
        "hwbp-failed" -> "el breakpoint no se pudo poner (perf_event_open falló; ¿perf_event_paranoid?)"
        null -> "el daemon no responde"
        else -> if (m.startsWith("no-module")) "módulo no cargado en ese pid: ${m.removePrefix("no-module").trim()} (usa modules --pid para ver la lista)" else m
    }

    private fun hwbpHex(v: Long) = "\"0x${java.lang.Long.toHexString(v)}\""
    private fun hwbpSamplesJson(ss: List<com.lordmacu.inspector.daemon.DaemonClient.Companion.HwbpSample>) = ss.joinToString(",", "[", "]") { s ->
        "{\"tid\":${s.tid},\"pc\":${hwbpHex(s.pc)},\"sp\":${hwbpHex(s.sp)},\"x\":${s.x.joinToString(",", "[", "]") { hwbpHex(it) }}" +
            (if (s.ret) ",\"ret\":true" else "") +
            (if (s.deref.isEmpty()) "" else ",\"deref\":" + s.deref.joinToString(",", "[", "]") { "{\"at\":${hwbpHex(it.at)},\"hex\":\"${it.hex}\"}" }) +
            (if (s.stack.isEmpty()) "" else ",\"stack\":" + s.stack.joinToString(",", "[", "]") { hwbpHex(it) }) + "}"
    }

    /** Memoria nativa de otro proceso de la app vía inspectord: sin sesión; la app habilitada la valida el daemon. */
    private fun pidMemory(req: QueryRequest.MemoryQuery): ByteArray {
        val d = com.lordmacu.inspector.daemon.DaemonClient()
        fun <T> Result<T>.ok(pkg: String): T = getOrElse { throw QueryException(daemonErr(it, pkg)) }
        return when (req) {
            is QueryRequest.Modules ->
                if (req.procs) {
                    val ps = d.pprocs(req.pkg).ok(req.pkg)
                    val pids = ps.map { it.pid }.toSet()
                    "{\"processes\":" + ps.joinToString(",", "[", "]") {
                        "{\"pid\":${it.pid},\"ppid\":${it.ppid},\"name\":${Json.quote(it.name)},\"main\":${it.name == req.pkg && it.ppid !in pids}}"
                    } + "}"
                } else if (req.regions) {
                    val pg = d.pregions(req.pkg, req.pid!!, req.from, req.to, !req.all).ok(req.pkg)
                    "{\"pid\":${req.pid},\"regions\":" + pg.regions.joinToString(",", "[", "]") {
                        "{\"address\":\"0x${java.lang.Long.toHexString(it.base)}\",\"size\":${it.size},\"perms\":${Json.quote(it.perms)},\"label\":${Json.quote(it.label)}}"
                    } + ",\"truncated\":${pg.truncated},\"nextFrom\":${if (pg.truncated) "\"0x${java.lang.Long.toHexString(pg.nextFrom)}\"" else "null"}}"
                } else NativeMem.modulesJson(null, d.pmaps(req.pkg, req.pid!!).ok(req.pkg), req.pid)
            is QueryRequest.NativeRead -> {
                val pid = req.pid!!
                val mods = if (NativeMem.parseModuleOffset(req.spec) != null) d.pmaps(req.pkg, pid).ok(req.pkg) else emptyList()
                // sin la etiqueta TBI/MTE del byte alto: así la reporta el daemon y así casa con los módulos
                val addr = try { NativeMem.resolve(req.spec) { mods } and 0x00FFFFFFFFFFFFFFL } catch (e: IllegalArgumentException) { throw QueryException(e.message ?: "dirección inválida") }
                val data = d.pread(req.pkg, pid, addr, req.len).ok(req.pkg)
                if (req.b64) NativeMem.readB64Json(addr, data, pid)
                else NativeMem.readJson(null, addr, data, NativeMem.locate(addr, mods.ifEmpty { d.pmaps(req.pkg, pid).getOrNull() ?: emptyList() }), pid)
            }
            is QueryRequest.NativeFind -> {
                val pid = req.pid!!
                val r = d.pfind(req.pkg, pid, NativeMem.parseHex(req.hex)!!, req.max, req.from, req.to, req.after, req.module).ok(req.pkg)
                NativeMem.findJson(null, r, d.pmaps(req.pkg, pid).getOrNull() ?: emptyList(), pid)
            }
            // opened==0 no es error: se devuelve igual (informativo; errno dice por qué) y el llamador decide.
            is QueryRequest.NativeHwbp ->
                if (req.watch) { if (req.stop) requireIntervene(req.pkg)  // stop=true SIGSTOPea el proceso objetivo
                    "{\"token\":${Json.quote(d.phwbpWatch(req.pkg, req.pid, req.addr, req.type, req.count, req.timeoutMs, req.len, req.derefSpec, req.ret, req.follow, req.stop, req.filterSpec, req.chainSpec, req.stack).ok(req.pkg))}}" }
                else {
                    val r = d.phwbp(req.pkg, req.pid, req.addr, req.type, req.count, req.timeoutMs, req.len, req.derefSpec, req.ret, req.stack).ok(req.pkg)
                    "{\"pid\":${req.pid},\"address\":${hwbpHex(req.addr)},\"opened\":${r.opened},\"of\":${r.of},\"errno\":${r.errno},\"samples\":" +
                        hwbpSamplesJson(r.samples) + ",\"hits\":${r.hits},\"timedout\":${r.timedout},\"alive\":${r.alive}" +
                        (if (r.retBankFull) ",\"retBankFull\":true" else "") + "}"
                }
            is QueryRequest.NativeHwbpPoll ->
                if (req.stop) { d.phwbpStop(req.pkg, req.token).ok(req.pkg); "{\"stopped\":true}" }
                else d.phwbpPoll(req.pkg, req.token).ok(req.pkg).let { (done, ss, retBankFull) ->
                    "{\"done\":$done,\"samples\":${hwbpSamplesJson(ss)}" + (if (retBankFull) ",\"retBankFull\":true" else "") + "}" }
            is QueryRequest.NativeHwbpResume -> { requireIntervene(req.pkg); d.phwbpResume(req.pkg, req.pid).ok(req.pkg); "{\"resumed\":true}" }
            // el archivo lo baja el CLI del PC (adb exec-out cat devicePath)
            is QueryRequest.Pcap -> d.pcap(req.pkg, req.iface, req.port, req.host, req.seconds, req.max).ok(req.pkg).let { (path, n) -> "{\"devicePath\":${Json.quote(path)},\"packets\":$n}" }
            is QueryRequest.Pdump -> d.pdump(req.pkg, req.pid, req.addr, req.len).ok(req.pkg).let { (path, n) -> "{\"devicePath\":${Json.quote(path)},\"bytes\":$n}" }
            else -> throw QueryException("Pedido de memoria inválido")
        }.toByteArray()
    }

    open fun sessions(pkg: String): ByteArray {
        if (pkg !in SessionStores.knownPackages(context)) return "[]".toByteArray()  // sin base: no se crea una vacía
        val store = SessionStores.tryGet(context, pkg).getOrElse { throw QueryException(it.message ?: "no se pudo abrir la base de $pkg") }
        return store.sessions().joinToString(",", "[", "]") { s ->
            "{\"id\":${s.id},\"name\":${Json.quote(s.name)},\"versionName\":${Json.quote(s.versionName)},\"startedAt\":${s.startedAt}," +
                "\"endedAt\":${s.endedAt ?: "null"},\"events\":${s.eventCount},\"hooks\":${s.hookCount},\"dropped\":${s.dropped}," +
                "\"nativeLibs\":${s.nativeLibs?.takeIf { it.startsWith("[") } ?: "null"}," +
                "\"importedFrom\":${s.importedFrom?.let { Json.quote(it) } ?: "null"},\"objIndexed\":${s.objIndexed}}"
        }.toByteArray()
    }

    /** Contador global de retención de escritura (I3): la demo de la fase 6 lee `maxMs` y exige ≤ 15 (objetivo 10). */
    open fun analysisPerf(): ByteArray {
        val s = com.lordmacu.inspector.store.WriteHold.snapshot()
        return ("{\"maxMs\":${s.maxMs},\"p99Ms\":${s.p99Ms},\"over15ms\":${s.over15},\"count\":${s.count}}").toByteArray()
    }

    open fun launch(pkg: String, trace: Boolean, traceMain: Boolean = false, nativeTls: Boolean = false, memCap: String = "", late: Boolean = false, procs: List<String> = emptyList(), webviewDbg: Boolean = false): ByteArray {
        // Solo espera al enlace con el servicio: el arranque de la app sigue en el controlador (estado en `screen`/la burbuja).
        val bound = runBlocking { withTimeoutOrNull(5_000) { InspectorConnection.launch(context, pkg, trace, traceMain, nativeTls, memCap, late, procs, webviewDbg); true } }
            ?: throw QueryException("el servicio del Inspector no respondió en 5 s")
        val state = (InspectorConnection.service.value?.live?.value?.get(pkg)?.state ?: SessionState.STARTING).name.lowercase()
        return "{\"pkg\":${Json.quote(pkg)},\"trace\":$trace,\"started\":$bound,\"state\":${Json.quote(state)}}".toByteArray()
    }

    open fun reconnect(pkg: String, pid: Int): ByteArray {
        // como launch (el daemon da not-enabled): sin esto una app deshabilitada con agente vivo seguía inspeccionable
        val settings = com.lordmacu.inspector.store.InspectorSettings.getInstance(context)
        if (pkg !in runBlocking { settings.enabledApps.first() }) throw QueryException("$pkg no está habilitada en el Inspector")
        val svc = service()
        svc.reconnect(pkg, pid)
        return "{\"pkg\":${Json.quote(pkg)},\"pid\":$pid,\"started\":true}".toByteArray()
    }

    // (pkg, sessionId) -> versionName de la sesión: evita una consulta SQL por pedido; el mapping ya lo cachea MappingStore (LRU de 2).
    private val versions = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, String>()

    /** Repo de memoria de la sesión viva de [pkg] y su id; sobrescribible en pruebas. La persistencia real la conecta 7b (hoy no guarda). */
    /** Sesión viva y grabando de [pkg], o null; sobrescribible en pruebas. */
    open fun liveRecording(pkg: String): com.lordmacu.inspector.service.LiveSession? =
        service().live.value[pkg]?.takeIf { it.sessionId > 0 && it.state == SessionState.RECORDING }

    // Specs pre-armados (se re-aplican en cada lanzamiento); sobrescribibles en pruebas.
    open fun nativeHookConfigs(pkg: String) = service().nativeHookConfigs(pkg)
    open fun saveNativeHookConfigs(pkg: String, list: List<com.lordmacu.inspector.memory.NativeHookConfig>) = service().saveNativeHookConfigs(pkg, list)
    open fun bpConfigs(pkg: String) = service().bpConfigs(pkg)
    open fun saveBpConfigs(pkg: String, list: List<com.lordmacu.inspector.intervene.BpConfig>) = service().saveBpConfigs(pkg, list)

    /** Mensaje de "no hay sesión viva": distingue nunca-lanzada de muerta/desconectada, para que una app que se reinició sola no caiga en un error que parece "no la lanzaste". */
    internal fun noLiveMsg(s: com.lordmacu.inspector.service.LiveSession?, pkg: String): String = when (s?.state) {
        null -> "sin sesión viva de $pkg: lánzala con app-launch y espera a que esté grabando"
        SessionState.DISCONNECTED -> "se perdió el enlace con $pkg (pid ${s.pid} sigue vivo): relánzala con app-launch para reengancharla" + (s.error?.let { " ($it)" } ?: "")
        SessionState.ENDED, SessionState.FAILED -> "la sesión de $pkg terminó" + (s.pid.takeIf { it > 0 }?.let { " (pid $it ya no responde; la app pudo reiniciarse sola)" } ?: "") + ": relánzala con app-launch para reengancharla" + (s.error?.let { " ($it)" } ?: "")
        else -> "la sesión de $pkg aún no está grabando: espera un momento"
    }

    open fun memoryRepo(pkg: String): Pair<MemoryRepo, Long> {
        val svc = service()
        val live = svc.live.value[pkg]?.takeIf { it.sessionId > 0 && it.state == SessionState.RECORDING }
            ?: throw QueryException(noLiveMsg(svc.live.value[pkg], pkg))
        val rpc = svc.rpc(pkg) ?: throw QueryException("sin conexión con el agente de $pkg: lánzala de nuevo con app-launch")
        val version = versions[pkg to live.sessionId]
            ?: svc.storeFor(pkg).sessions().firstOrNull { it.id == live.sessionId }?.versionName?.also { versions[pkg to live.sessionId] = it }
        val d = version?.let { runCatching { svc.mappingFor(pkg, it) }.getOrNull() }
        return MemoryRepo(rpc, MemoryStore(svc.storeFor(pkg)), live.sessionId, NameResolver.of(d), d, System::currentTimeMillis) to live.sessionId
    }

    /** Capturas guardadas de la sesión pedida (viva, última o por id); sirven también con la sesión cerrada. Sobrescribible en pruebas. */
    open fun captureRepo(pkg: String, session: Long?): Pair<CaptureRepo, Long> {
        val svc = service()
        val (_, info) = resolveSession(svc, pkg, session)
        return svc.captureRepo(pkg, info.id, info.versionName) to info.id
    }

    /**
     * Cola del JSON de `call --observe`: `,"filtered","capturesComplete","captures":[≤50],"ops":{capture-ops sobre esas filas}`.
     * Las capturas se atribuyen por el reqId del CALL (el agente lo graba en cada captura disparada dentro de la llamada), no por hilo ni por
     * rango de ids: otra llamada o trabajo de UI del mismo hilo no se cuelan. El filtro va en SQL antes del límite.
     */
    private fun observedJson(repo: CaptureRepo, sid: Long, callId: Int, maxId: Long): String {
        // reqId 0 = el agente no lo informó: sin etiqueta no se puede atribuir nada, y no se afirma que esté completo
        if (callId == 0) return ",\"filtered\":false,\"capturesComplete\":false,\"captures\":[],\"ops\":null,\"note\":\"el agente no etiquetó la llamada: reinicia la app con el Inspector actual\"}"
        val settled = com.lordmacu.inspector.capture.CallObserve.settle({ repo.listByCall(callId, maxId, CALL_ROWS) }, limit = CALL_ROWS)
        val rows = settled.rows
        val list = rows.take(50).joinToString(",", "[", "]") {
            "{\"id\":${it.id},\"method\":${com.lordmacu.inspector.util.Json.quote(it.name)},\"phase\":\"${if (it.phase == 1) "return" else "entry"}\",\"summary\":${com.lordmacu.inspector.util.Json.quote(it.summary)}}"
        }
        val ops = com.lordmacu.inspector.capture.CaptureOps.group(rows.mapNotNull { repo.get(it.id) })
        return ",\"filtered\":true,\"capturesComplete\":${settled.complete},\"captures\":$list,\"ops\":${MemoryJson.captureOps(sid, ops, false)}}"
    }

    /** [names] = ganchos cuyas filas se listan; [unverified] = los que NO se pueden atribuir a la clase pedida con la metadata de la sesión. */
    class HookResolution(val names: List<String>, val unverified: Set<String>)

    open fun captureHookNames(pkg: String, sessionId: Long, method: String, installed: List<String> = emptyList()): List<String> =
        resolveCaptureHooks(pkg, sessionId, method, installed).names

    /**
     * INVARIANTE: un gancho cuya clase no se puede verificar NUNCA se adjudica en silencio. Verificado = nombre planeado hoy para ESA clase
     * (con su hash de clase+método+firma). Un gancho instalado que casa `Simple.método` pero no es planeado por nadie (pelado legacy o
     * ya sin config tras `--clear`) no dice a qué clase pertenece: se lista pero va en [HookResolution.unverified] y quien compare debe
     * tratarlo como ambiguo. (Guardar la clase declarante al instalar queda como mejora futura.)
     */
    fun resolveCaptureHooks(pkg: String, sessionId: Long, method: String, installed: List<String> = emptyList(), laxMatch: Boolean = false, sigsOf: (List<String>) -> Map<String, Set<String>> = { emptyMap() }): HookResolution {
        val cls = method.substringBeforeLast('.'); val m = method.substringAfterLast('.')
        val host = captureHost()
        val plans = CapturePlanner.planAll(host.configs(pkg), host.mapping(pkg, sessionId))
        fun namesOf(l: List<Pair<CaptureConfig, com.lordmacu.inspector.capture.CapturePlan>>) =
            l.flatMap { (_, p) -> p.lines.map { it.split('|').getOrElse(4) { "" } } }.distinct()
        val planned = namesOf(plans.filter { it.first.realClass == cls && it.first.realMethod == m })
        val base = listOf(false, true).map { CaptureConfig(cls, m, predicate = it).baseName() }
        // REGLA: un nombre PELADO (sin sufijo-hash de clase+método+firma) no dice a qué clase pertenece (el plan de hoy puede reutilizarlo
        // para otra clase tras limpiar): es SIEMPRE no verificable. Solo un nombre con sufijo que casa el plan de la clase es verificado.
        fun bare(n: String) = !CaptureConfig.SUFFIX.containsMatchIn(n)
        if (installed.isEmpty()) { val n = planned.ifEmpty { base }; return HookResolution(n, n.filter(::bare).toSet()) }
        val rx = Regex("^(" + base.joinToString("|") { Regex.escape(it) } + ")(\\.h[0-9a-f]{16})?$")
        // `_<6hex>` legacy: solo si el 6hex es el hash viejo (shortHash de clase|método|firma) de ESTE método para alguna firma conocida;
        // otro 6hex es el nombre literal de otro método (p. ej. `read_2a45bf`). Se descubre pero no prueba la clase (va a unverified).
        val legacyRx = Regex("^(" + base.joinToString("|") { Regex.escape(it) } + ")_([0-9a-f]{6})$")
        // el scan de firmas solo corre si hay candidatos con forma legacy para ESTE método; con ganchos `.h<16hex>` no se toca la sesión
        val legacyCands = installed.filter { legacyRx.matches(it) }
        val installedSigs = if (legacyCands.isEmpty()) emptyMap() else sigsOf(legacyCands)
        val cfgSigs = plans.filter { it.first.realClass == cls && it.first.realMethod == m }.mapNotNull { it.first.realSig }
        fun legacyOf(n: String): Boolean {
            val h = legacyRx.matchEntire(n)?.groupValues?.get(2) ?: return false
            return (listOf("*") + cfgSigs + installedSigs[n].orEmpty()).any { CaptureConfig.shortHash("$cls|$m|$it") == h }
        }
        val ofOthers = namesOf(plans.filter { (c, _) -> c.realClass != cls && rx.matches(c.hookName()) }).toSet()
        val inst = installed.filter { (rx.matches(it) || legacyOf(it)) && it !in ofOthers }
        val strict = (planned + inst).distinct().ifEmpty { base }
        // fallback laxo (solo método / nombre pegado / variante de hash): lista pero NUNCA verifica la clase
        // shortcut: la clase ofuscada sale solo de la línea de plan VIVA; un gancho instalado sin plan (tras `clear`, restos de predicado)
        // no la tiene y no casa por fragmento ofuscado. Solución completa: persistir clase declarante real+ofuscada en hook_defs.
        val obfHooks = if (!laxMatch) emptySet() else plans.flatMap { (_, p) -> p.lines.mapNotNull { l ->
            val f = l.split('|'); val o = f[0].removePrefix("L").removeSuffix(";").replace('/', '.')
            if (method.isNotEmpty() && o.contains(method, ignoreCase = true)) f.getOrNull(4) else null } }.toSet()
        val lax = if (!laxMatch) emptyList() else installed.filter { it !in strict && it !in ofOthers && (CaptureConfig.hookMatches(it, method) || it in obfHooks) }
        val names = strict + lax
        val unverified = names.filter { bare(it) || (it !in planned) }.toSet()
        return HookResolution(names, unverified)
    }

    interface StateHost {
        fun config(pkg: String): StateConfig
        fun save(pkg: String, c: StateConfig): Int
        fun live(pkg: String): com.lordmacu.inspector.service.LiveSession?
        fun mapping(pkg: String, sessionId: Long): com.lordmacu.inspector.mapping.Deobfuscator?
        suspend fun watchNow(pkg: String, w: StateWatch): com.lordmacu.inspector.service.StateLive?
        suspend fun unwatchNow(pkg: String, key: String): Boolean
        suspend fun frameworksNow(pkg: String, on: Boolean): String?
    }

    open fun stateHost(): StateHost {
        val svc = service()
        return object : StateHost {
            override fun config(pkg: String) = svc.stateConfig(pkg)
            override fun save(pkg: String, c: StateConfig) = svc.saveStateConfig(pkg, c)
            override fun live(pkg: String) = svc.live.value[pkg]
            override fun mapping(pkg: String, sessionId: Long) =
                svc.storeFor(pkg).sessions().firstOrNull { it.id == sessionId }?.let { runCatching { svc.mappingFor(pkg, it.versionName) }.getOrNull() }
            override suspend fun watchNow(pkg: String, w: StateWatch) = svc.stateWatchNow(pkg, w)
            override suspend fun unwatchNow(pkg: String, key: String) = svc.stateUnwatchNow(pkg, key)
            override suspend fun frameworksNow(pkg: String, on: Boolean) = svc.stateFrameworksNow(pkg, on)
        }
    }

    /** Sesión pedida (viva, última o por id) y su store; sobrescribible en pruebas. */
    open fun stateSession(pkg: String, session: Long?) = resolveSession(service(), pkg, session)

    private fun stateRecording(host: StateHost, pkg: String) = host.live(pkg)?.takeIf { it.sessionId > 0 && it.state == SessionState.RECORDING }

    private fun addWatch(host: StateHost, pkg: String, w: StateWatch): String {
        w.error()?.let { throw QueryException(it) }
        val old = synchronized(cfgLock) {  // cada conexión en su hilo: leer-modificar-guardar sin perder un alta paralela
            val all = host.config(pkg).watches
            if (all.none { it.key == w.key } && all.size >= StateConfigStore.MAX)
                throw QueryException("Ya hay ${StateConfigStore.MAX} vigilancias (máx. 32 por app): quita alguna con state $pkg unwatch <id>")
            host.save(pkg, host.config(pkg).copy(watches = all.filter { it.key != w.key } + w))
            all.firstOrNull { it.key == w.key }
        }
        val live = stateRecording(host, pkg) != null
        // I4: la misma ubicación con otro largo o modo es otra vigilancia en el agente: se quita antes la vieja (libera su ranura hw).
        // El agente no cambia los flags de un campo ya armado (su alta Existing los ignora): otro --full también se quita antes.
        val rearm = old != null && ((old.native && (old.kind != w.kind || old.len != w.len)) || (!old.native && !old.isReturn && old.full != w.full))
        if (live && rearm) runBlocking { withTimeoutOrNull(STATE_WAIT_MS) { host.unwatchNow(pkg, w.key) } }
        val r = if (live) runBlocking { withTimeoutOrNull(STATE_WAIT_MS) { host.watchNow(pkg, w) } } else null
        // Sin watchId el agente (o el plan) rechazó la vigilancia: queda guardada, pero no está instalada ahora.
        val failed = r != null && r.watchId == null
        val applied = if (failed) "error" else if (r != null) "now" else "relaunch"
        val status = when {
            r != null -> r.note ?: "instalada"
            live -> "guardada; el agente no respondió a tiempo (se aplica al relanzar la app)"
            else -> "guardada (se aplica al relanzar la app)"
        }
        return "{\"id\":${Json.quote(w.target)},\"applied\":${Json.quote(applied)},\"watchId\":${r?.watchId ?: "null"},\"status\":${Json.quote(status)},\"outOfLimit\":0}"  // outOfLimit: siempre 0, se conserva porque el contrato solo crece
    }

    open fun state(req: QueryRequest.StateQuery): ByteArray {
        val host = stateHost()
        fun q(s: String) = Json.quote(s)
        val text: String = when (req) {
            is QueryRequest.State -> { val (st, i) = stateSession(req.pkg, req.session); StateQueries.currentJson(st, i.id, host.mapping(req.pkg, i.id)) }
            is QueryRequest.StateHistory -> { val (st, i) = stateSession(req.pkg, req.session)
                StateQueries.historyJson(st, i.id, host.mapping(req.pkg, i.id), req.id, req.obj, req.after, req.limit) }
            is QueryRequest.StateSearch -> { val (st, i) = stateSession(req.pkg, req.session)
                StateQueries.searchJson(st, i.id, host.mapping(req.pkg, i.id), req.text, req.ignoreCase, req.limit, after = req.after) }
            is QueryRequest.StateValue -> { val (st, i) = stateSession(req.pkg, req.session)
                StateQueries.valueChunk(st, i.id, req.seq, req.offset, req.limit) }
            is QueryRequest.StateAdd -> addWatch(host, req.pkg,
                if (req.target.endsWith("@return")) StateWatch(req.target, kind = "return", sig = req.sig) else StateWatch(req.target, req.initial, full = req.full))
            is QueryRequest.StateAddNative -> addWatch(host, req.pkg, StateWatch(
                NativeSpec.key(req.spec) ?: throw QueryException("Escribe modulo.so+0xOFFSET o 0xDIRECCION"),
                kind = if (req.hw) "hw" else "poll", len = req.len, periodMs = req.periodMs))
            is QueryRequest.StateRemove -> {
                synchronized(cfgLock) {
                    val all = host.config(req.pkg).watches
                    if (all.none { it.key == req.target }) throw QueryException("No hay ninguna vigilancia ${req.target}")
                    host.save(req.pkg, host.config(req.pkg).copy(watches = all.filter { it.key != req.target }))
                }
                val now = stateRecording(host, req.pkg) != null && runBlocking { withTimeoutOrNull(STATE_WAIT_MS) { host.unwatchNow(req.pkg, req.target) } } == true
                "{\"id\":${q(req.target)},\"removed\":true,\"applied\":${q(if (now) "now" else "relaunch")}}"
            }
            is QueryRequest.StateFrameworks -> {
                synchronized(cfgLock) { host.save(req.pkg, host.config(req.pkg).copy(frameworks = req.on)) }
                val r = if (stateRecording(host, req.pkg) != null) runBlocking { withTimeoutOrNull(STATE_WAIT_MS) { host.frameworksNow(req.pkg, req.on) } } else null
                "{\"frameworks\":${req.on},\"applied\":${q(if (r != null) "now" else "relaunch")},\"status\":${q(r ?: "guardado (se aplica al relanzar la app)")}}"
            }
            is QueryRequest.StateFromView -> return fromView(req)
            is QueryRequest.StateList -> {
                val live = host.live(req.pkg)
                val rec = stateRecording(host, req.pkg)
                // ids con eventos en la sesión viva (el comodín Clase.* cubre todos los campos de la clase)
                val active: Set<String> = if (rec == null) emptySet() else runCatching {
                    val (st, i) = stateSession(req.pkg, rec.sessionId)
                    val d = host.mapping(req.pkg, i.id)
                    val withEvents = st.hookIdsWithEvents(i.id, "state")  // una consulta, no una por definición (I5)
                    st.hookDefs(i.id).values.filter { it.category == "state" && it.hookId in withEvents }.map { StateQueries.watchId(it, d) }.toSet()
                }.getOrDefault(emptySet())
                val items = host.config(req.pkg).watches.joinToString(",") { w ->
                    val l = live?.stateWatches?.get(w.key)
                    val hit = active.any { it == w.target || (w.field == "*" && it.startsWith(w.realClass + ".")) }
                    val status = if (hit) "activa" else if (live != null && l != null) l.note ?: "instalada" else "guardada"
                    "{\"id\":${q(w.target)},\"initial\":${w.initial},\"watchId\":${l?.watchId ?: "null"},\"status\":${q(status)}}"
                }
                "{\"live\":${rec != null},\"sessionId\":${rec?.sessionId ?: "null"},\"frameworks\":${host.config(req.pkg).frameworks},\"frameworksStatus\":${live?.stateFrameworks?.let { q(it) } ?: "null"},\"watches\":[$items]}"
            }
        }
        return text.toByteArray()
    }

    /** Lo que `capture` necesita del servicio; separado para probarlo sin él. */
    interface CaptureHost {
        fun configs(pkg: String): List<CaptureConfig>
        fun save(pkg: String, list: List<CaptureConfig>): Int
        fun live(pkg: String): com.lordmacu.inspector.service.LiveSession?
        fun mapping(pkg: String, sessionId: Long): com.lordmacu.inspector.mapping.Deobfuscator?
        fun hookCounts(pkg: String, sessionId: Long): List<com.lordmacu.inspector.store.CaptureHookCounts>
        fun addCapture(pkg: String, cfg: CaptureConfig): Boolean
    }

    open fun captureHost(): CaptureHost {
        val svc = service()
        return object : CaptureHost {
            private fun info(pkg: String, sid: Long) = svc.storeFor(pkg).sessions().firstOrNull { it.id == sid }
            override fun configs(pkg: String) = svc.captureConfigs(pkg)
            override fun save(pkg: String, list: List<CaptureConfig>) = svc.saveCaptureConfigs(pkg, list)
            override fun live(pkg: String) = svc.live.value[pkg]
            override fun mapping(pkg: String, sessionId: Long) = info(pkg, sessionId)?.let { runCatching { svc.mappingFor(pkg, it.versionName) }.getOrNull() }
            override fun hookCounts(pkg: String, sessionId: Long) = info(pkg, sessionId)?.let { svc.captureRepo(pkg, it.id, it.versionName).hookCounts() }.orEmpty()
            override fun addCapture(pkg: String, cfg: CaptureConfig) = svc.addCapture(pkg, cfg)
        }
    }

    /**
     * `capture` REEMPLAZA la configuración guardada de ese método (solo se conserva la clave clase+método+firma) y repite las opciones
     * efectivas. Un gancho NUEVO y encendido se manda ya a la app conectada; un cambio o `--off` se aplica al relanzarla.
     */
    internal fun capture(req: QueryRequest.Capture): String {
        val host = captureHost()
        val cfg = CaptureConfig(req.cls, req.method, req.sig, req.depth, req.copyThis, req.copyArgs, req.copyRet, req.rate ?: 20, on = !req.off, stack = req.stack).clamped()
        cfg.error()?.let { throw QueryException(it) }
        val (isNew, dropped) = synchronized(cfgLock) {
            val all = host.configs(req.pkg)
            all.none { it.key == cfg.key } to host.save(req.pkg, all.filter { it.key != cfg.key } + cfg)
        }
        val live = host.live(req.pkg)?.takeIf { it.sessionId > 0 && it.state == SessionState.RECORDING }
        val sent = isNew && cfg.on && live != null && host.addCapture(req.pkg, cfg)
        val plan = CapturePlanner.plan(cfg, live?.let { host.mapping(req.pkg, it.sessionId) })
        val name = cfg.hookName()
        fun current() = host.live(req.pkg)?.captures.orEmpty().filterKeys { it == name || it.startsWith(name + "_") }
        if (sent) { // el HOOKS_RESULT llega en milisegundos: se espera un poco para devolver el estado real
            val end = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < end && current().let { it.isEmpty() || it.values.any { c -> c.state == null } }) Thread.sleep(50)
        }
        val hooks = current()
        val counts = if (live != null) host.hookCounts(req.pkg, live.sessionId).associateBy { it.name } else emptyMap()
        // "activa" = ya guardó capturas (el agente no repite el estado: se deduce aquí)
        fun stateName(c: com.lordmacu.inspector.service.CaptureLive) = when {
            c.stored > 0 -> "activa"
            else -> when (c.state) { 0 -> "instalada"; 1 -> "se armará al cargar su clase"; 2 -> "no disponible"; 3 -> "inválida"; else -> "pendiente (sin respuesta del agente)" }
        }
        val hooksJson = hooks.entries.joinToString(",", "[", "]") { (n, c) ->
            val k = counts[n]
            "{\"name\":${Json.quote(n)},\"state\":${Json.quote(stateName(c))},\"omitted\":${maxOf(c.omitted, k?.omitted ?: 0)},\"trimmed\":${maxOf(c.trimmed, k?.trimmed ?: 0)}," +
                "\"stored\":${c.stored},\"note\":${Json.quote(c.note)}}"
        }
        val state = when {
            !cfg.on -> "guardada, apagada (se aplica al relanzar la app)"
            sent -> hooks.values.firstOrNull()?.let { stateName(it) } ?: "pendiente (sin respuesta del agente)"
            else -> "guardada (se aplica al relanzar la app)"
        }
        // gancho sin instalar (clase equivocada, p. ej. nombres cortos repetidos por R8): quién declara el método entre las clases de la app
        // nombres RUNTIME (con mapping, Foo.sign puede ser a.b): salen de la línea del plan, que es lo que se armó de verdad
        // CapturePlanner puede dar varios destinos runtime (sobrecargas ofuscadas con nombres distintos): se comprueba CADA uno
        val targets = plan.lines.map { it.split('|') }.map { (it.getOrNull(0)?.removePrefix("L")?.removeSuffix(";")?.replace('/', '.') ?: cfg.realClass) to (it.getOrNull(1) ?: cfg.realMethod) }
            .distinct().ifEmpty { listOf(cfg.realClass to cfg.realMethod) }
        class Cand(val cls: String, val method: String, val ms: List<PredMethod>, val nat: Int, val more: Boolean)
        val candidates = if (sent && hooks.values.any { it.stored == 0L && (it.state == 1 || it.state == 2) }) {
            // un "no declara" definitivo (lista completa) gana; el parcial (>20 clases) solo vale si ningún destino es definitivo
            var partial: Cand? = null
            var definitive: Cand? = null
            // plazo compartido muy por debajo de los 30 s del transporte del CLI: la config ya se guardó, no se pierde la respuesta por un lookup atascado
            val deadline = android.os.SystemClock.elapsedRealtimeNanos() + DIAG_DEADLINE_MS * 1_000_000  // reloj monótono: un ajuste de la hora del dispositivo no estira ni recorta el plazo
            for ((rtCls, rtMethod) in targets) {
                val left = (deadline - android.os.SystemClock.elapsedRealtimeNanos()) / 1_000_000
                if (left <= 0) break
                // hilo propio: al vencer el plazo se interrumpe (cancela el runBlocking y libera el RPC pendiente) y un lookup vencido ya no manda su scan
                val job = java.util.concurrent.FutureTask { runCatching { classesPage(req.pkg, 3, rtMethod, 0, 20) }.getOrNull() }
                Thread(job, "capture-diag").apply { isDaemon = true; start() }
                // espera en rebanadas cortas recomprobando el deadline (el timeout de get no cuenta el suspend); vencido: se cancela y NO se acepta el resultado
                var page: AgentMessage.ClassList? = null
                var expired = false
                while (true) {
                    if (deadline - android.os.SystemClock.elapsedRealtimeNanos() <= 0) { job.cancel(true); expired = true; break }
                    try {
                        val r = job.get(minOf(250L, maxOf(1L, (deadline - android.os.SystemClock.elapsedRealtimeNanos()) / 1_000_000)), java.util.concurrent.TimeUnit.MILLISECONDS)
                        if (deadline - android.os.SystemClock.elapsedRealtimeNanos() <= 0) { expired = true } else page = r
                        break
                    } catch (e: java.util.concurrent.TimeoutException) { /* otra rebanada */ } catch (e: Exception) { break }
                }
                if (expired) break
                if (page == null) continue
                val ms = flatten(page!!, true)
                if (ms.any { it.cls == rtCls }) continue
                val c = Cand(rtCls, rtMethod, ms, page!!.nativeSkipped, page!!.truncated)
                if (!c.more) { definitive = c; break }
                if (partial == null) partial = c
            }
            definitive ?: partial
        } else null
        val candJson = candidates?.let { c ->
            val hint = if (c.more) "hay más clases con ${c.method} (lista parcial: la clase pedida puede estar entre las no listadas); usa capture --declares ${c.method} --in-app para verlas todas"
                else if (c.ms.isEmpty()) "no hay métodos armables llamados ${c.method} en las clases cargadas de la app" + (if (c.nat > 0) " (${c.nat} nativos: usa native_hook)" else "; ¿native? usa native_hook")
                else "${c.cls} no declara ${c.method}; usa capture --declares ${c.method} --in-app"
            ",\"candidates\":${c.ms.joinToString(",", "[", "]") { "{\"class\":${Json.quote(it.cls)},\"sig\":${Json.quote(it.sig)}}" }},\"hint\":${Json.quote(hint)}"
        }.orEmpty()
        return "{\"sessionId\":${live?.sessionId ?: "null"},\"method\":${Json.quote(cfg.realClass + "." + cfg.realMethod)},\"sig\":${Json.quote(cfg.realSig)}," +
            "\"on\":${cfg.on},\"depth\":${cfg.depth},\"this\":${cfg.copyThis},\"args\":${cfg.copyArgs},\"ret\":${cfg.copyRet},\"rate\":${cfg.perSec}," +
            "\"applied\":${Json.quote(if (sent) "now" else "relaunch")},\"lines\":${plan.lines.joinToString(",", "[", "]") { Json.quote(it) }},\"reason\":${Json.quote(plan.reason)}," +
            "\"outOfLimit\":$dropped,\"state\":${Json.quote(state)},\"hooks\":$hooksJson$candJson}"
    }

    /** Vacía las capturas guardadas (puntuales y de predicado); nunca toca datos de la app. Los ganchos vivos siguen hasta relanzar. */
    internal fun captureClear(req: QueryRequest.CaptureClear): String {
        val host = captureHost()
        val n = synchronized(cfgLock) { host.configs(req.pkg).size.also { host.save(req.pkg, emptyList()) } }
        return "{\"cleared\":$n,\"applied\":\"relaunch\"}"
    }

    /** Una página de CLASSES (modo 1 retorno o 3 declara, solo clases de la app); seam para probar el predicado sin agente. */
    open fun classesPage(pkg: String, mode: Int, query: String, from: Int, max: Int): AgentMessage.ClassList {
        val (repo, _) = memoryRepo(pkg)
        return mem { repo.classes(mode, query, true, from, max) }
    }

    /** Método armable que devuelve el tipo pedido: clase y método tal como los da el agente + descriptor exacto. */
    private data class PredMethod(val cls: String, val method: String, val sig: String)

    private fun flatten(page: AgentMessage.ClassList, keepNoArgs: Boolean = false) = page.classes.flatMap { c ->
        c.methods.filter { (keepNoArgs || !it.sig.startsWith("()")) && !it.name.startsWith("<") }
            .map { PredMethod(c.cls.removePrefix("L").removeSuffix(";").replace('/', '.'), it.name, it.sig) }
    }

    /** `nativeSkipped` solo en `--declares`: los nativos con ese nombre no se arman por breakpoint; con `n>0` añade pista accionable a native_hook. */
    private fun nativeJson(req: QueryRequest.CapturePredicate, n: Int, noneArmable: Boolean): String {
        if (req.declares == null) return ""
        val hint = if (n == 0) "" else ",\"hint\":" + Json.quote(
            if (noneArmable) (if (n == 1) "\"${req.declares}\" es nativo" else "los $n \"${req.declares}\" son nativos") +
                " (impl. en un .so; típico de ofuscadores Java→nativo): el breakpoint no engancha nativos — captúralos con native_hook (hw:true)"
            else "además hay $n \"${req.declares}\" nativo(s) omitido(s): para esos usa native_hook (hw:true)")
        return ",\"nativeSkipped\":$n$hint"
    }

    private fun predJson(l: List<PredMethod>) = l.joinToString(",", "[", "]") { "{\"class\":${Json.quote(it.cls)},\"method\":${Json.quote(it.method)},\"sig\":${Json.quote(it.sig)}}" }

    /**
     * Cursor `scannedTo`: sin recorte vale tal cual. Si el recorte deja clases enteras sin mostrar se omite (seguirlo las saltaría).
     * Si solo se recorta la cola de la última clase vale, pero --from avanza por CLASE: las firmas omitidas se saltan, y se avisa cómo recuperarlas.
     */
    private fun cursorJson(page: AgentMessage.ClassList, listCut: Boolean, skipsClasses: Boolean) = when {
        !listCut -> "\"scannedTo\":${page.scannedTo},"
        skipsClasses -> "\"scannedTo\":null,\"hint\":\"la lista se recortó y quedan clases sin mostrar: repite con un --max menor (clases por página) para poder seguir con --from\","
        else -> "\"scannedTo\":${page.scannedTo},\"hint\":\"la lista se recortó dentro de la última clase: seguir con --from scannedTo SALTA las firmas omitidas; para verlas repite con un --max menor (p. ej. 1) o corre `classes --in-app` con el mismo predicado (--declares/--returns) y los mismos --from/--max (sin --in-app `classes` incluye el framework y llena la página)\","
    }

    private fun predMode(req: QueryRequest.CapturePredicate) = if (req.declares != null) 3 else 1
    private fun predQuery(req: QueryRequest.CapturePredicate) = req.declares ?: req.returns!!

    /** Recorre TODAS las páginas de clases (siguiendo scannedTo); rechaza en cuanto los métodos armables pasan del tope. */
    private fun walkAll(req: QueryRequest.CapturePredicate): Pair<List<PredMethod>, Int> {
        val out = LinkedHashSet<PredMethod>()  // sin repetidos: una clase que carga durante el recorrido puede salir en dos páginas
        var from = 0; var natives = 0
        repeat(MAX_PAGES) {
            val page = classesPage(req.pkg, predMode(req), predQuery(req), from, 500)
            out += flatten(page, req.declares != null)
            if (from == 0) natives = page.nativeSkipped  // el agente cuenta los nativos de TODO el recorrido desde `from`: solo vale la primera página (sumar páginas los repetiría)
            if (out.size > MAX_PREDICATE) throw QueryException("Casan más de $MAX_PREDICATE métodos (${out.size} y contando), más del tope de $MAX_PREDICATE: acota (otro tipo de retorno o clases más específicas)")
            if (!page.truncated) return out.toList() to natives
            if (page.scannedTo <= from) throw QueryException("El agente no avanza al paginar las clases (scannedTo=${page.scannedTo}): no se puede contar todo para armar")
            from = page.scannedTo
        }
        throw QueryException("Demasiadas páginas de clases (más de $MAX_PAGES): acota para armar")
    }

    /** Dry-run de `capture --returns|--declares`: lista (aplanada, solo métodos con argumentos) y cuenta lo que casa. Con --arm recorre todo (ignora --from/--max). */
    internal fun capturePredicate(req: QueryRequest.CapturePredicate): String {
        val methods: List<PredMethod>
        val matched: Int
        val natives: Int
        if (!req.arm) {
            val page = classesPage(req.pkg, predMode(req), predQuery(req), req.from, req.max)
            methods = flatten(page, req.declares != null)
            // truncada: `total` (clases desde from) es la cota del trabajo; completa: los métodos armables reales
            matched = if (page.truncated) page.total else methods.size
            val shown = methods.take(MAX_LISTED) // la lista se acota (la respuesta cabe en ~24 KB); matched sigue siendo el conteo real
            return "{\"matched\":$matched,\"truncated\":${page.truncated},\"listed\":${shown.size},\"listTruncated\":${shown.size < methods.size},${cursorJson(page, shown.size < methods.size, shown.map { it.cls }.toSet().size < methods.map { it.cls }.toSet().size)}\"methods\":${predJson(shown)}${nativeJson(req, page.nativeSkipped, methods.isEmpty())}}"
        }
        val walked = walkAll(req); methods = walked.first; natives = walked.second; matched = methods.size
        val host = captureHost()
        // perSec=burst=5 (la ráfaga por defecto × 64 ganchos inundaría la traza) y firma exacta, nunca `*`
        val cfgs = methods.map { CaptureConfig(it.cls, it.method, it.sig, perSec = 5, burst = 5, predicate = true, stack = req.stack).clamped() }
        cfgs.firstNotNullOfOrNull { it.error() }?.let { throw QueryException(it) }
        class Saved(val fresh: List<CaptureConfig>, val dropped: Int, val replaced: Int, val changed: Boolean)
        val r = synchronized(cfgLock) {
            val all = host.configs(req.pkg)
            val keys = cfgs.map { it.key }.toSet()
            // armar por predicado REEMPLAZA el conjunto anterior de predicado (las capturas puntuales no se tocan)
            val rest = all.filter { it.key !in keys && !it.predicate }
            if (rest.size + cfgs.size > com.lordmacu.inspector.capture.CaptureConfigStore.MAX)
                throw QueryException("No caben: hay ${rest.size} capturas puntuales guardadas y el tope es ${com.lordmacu.inspector.capture.CaptureConfigStore.MAX}; acota el predicado")
            val byKey = all.associateBy { it.key }
            val fresh = cfgs.filter { it.key !in byKey }
            Saved(fresh, host.save(req.pkg, rest + cfgs), all.count { it.predicate && it.key !in keys }, cfgs.any { byKey[it.key].let { o -> o != null && o != it } })
        }
        val live = host.live(req.pkg)?.takeIf { it.sessionId > 0 && it.state == SessionState.RECORDING }
        val sent = live != null && r.fresh.map { host.addCapture(req.pkg, it) }.count { it } == r.fresh.size
        // una clave ya guardada que cambió (p. ej. re-armar tras --off) no se reenvía al agente: hasta relanzar no se nota
        // y si se reemplazó un conjunto anterior, sus ganchos viejos siguen vivos en el agente hasta relanzar
        val applied = if (live != null && sent && !r.changed && r.replaced == 0) "now" else "relaunch"
        return "{\"matched\":$matched,\"armed\":${predJson(methods)},\"applied\":${Json.quote(applied)},\"replaced\":${r.replaced},\"outOfLimit\":${r.dropped}${nativeJson(req, natives, methods.isEmpty())}}"
    }

    /** Corre una consulta de memoria con tope de [timeoutMs] y errores en español (agente sin memoria, ocupado, tiempo agotado). */
    private fun <T> mem(timeoutMs: Long = MEM_TIMEOUT_MS, openingField: Boolean = false, agentMsg: Boolean = false, f: suspend () -> T): T = try {
        runBlocking { withTimeout(timeoutMs) { f() } }
    } catch (e: MemoryException) {
        throw QueryException(when {
            e.status == 6 && openingField -> "No se puede abrir ese campo: es primitivo, String o null, o el índice no existe"
            e.status == 3 && !agentMsg -> GONE  // native-hook: el mensaje del agente ("el patrón no aparece…") es el útil
            else -> e.message ?: "error de memoria"
        })
    } catch (e: TimeoutCancellationException) {
        throw QueryException("tiempo agotado: la app no respondió a la consulta de memoria")
    } catch (e: IllegalArgumentException) {
        throw QueryException("Pedido de memoria inválido")
    }

    /**
     * Comandos de memoria de la PC. Los handles valen mientras la sesión viva siga conectada a la app. Si la PC cierra el socket
     * a mitad, la consulta sigue hasta su fin (máx. ~65 s; alloc, su ventana + 65 s) reteniendo la ranura y el agente: no hay cancelación.
     */
    open fun memory(req: QueryRequest.MemoryQuery): ByteArray = when {
        req is QueryRequest.Modules && (req.pid != null || req.procs) -> pidMemory(req)
        req is QueryRequest.NativeRead && req.pid != null -> pidMemory(req)
        req is QueryRequest.NativeFind && req.pid != null -> pidMemory(req)
        req is QueryRequest.NativeHwbp || req is QueryRequest.NativeHwbpPoll || req is QueryRequest.NativeHwbpResume || req is QueryRequest.Pcap || req is QueryRequest.Pdump -> pidMemory(req)
        else -> memoryAgent(req)
    }

    private fun memoryAgent(req: QueryRequest.MemoryQuery): ByteArray = when (req) {
        is QueryRequest.NativeHwbp, is QueryRequest.NativeHwbpPoll, is QueryRequest.NativeHwbpResume, is QueryRequest.Pcap, is QueryRequest.Pdump -> throw QueryException("se atiende en pidMemory")  // inalcanzable: memory() lo enruta; satisface la exhaustividad
        is QueryRequest.HeapHisto -> {
            val (repo, sid) = memoryRepo(req.pkg)
            val h = mem { repo.histo(req.top) }
            MemoryJson.histo(sid, h.pauseNs, h.objects, h.bytes, h.rows)
        }
        is QueryRequest.Modules -> {
            val (repo, sid) = memoryRepo(req.pkg)
            NativeMem.modulesJson(sid, mem { repo.modules() })
        }
        is QueryRequest.NativeRead -> {
            val (repo, sid) = memoryRepo(req.pkg)
            val (addr, data, mods) = mem {
                val mods = repo.modules()
                val addr = try { NativeMem.resolve(req.spec) { mods } } catch (e: IllegalArgumentException) { throw QueryException(e.message ?: "dirección inválida") }
                Triple(addr, repo.nativeRead(addr, req.len), mods)
            }
            if (req.b64) NativeMem.readB64Json(addr, data) else NativeMem.readJson(sid, addr, data, NativeMem.locate(addr, mods))
        }
        is QueryRequest.DexScan -> {
            val (repo, sid) = memoryRepo(req.pkg)
            NativeMem.dexJson(sid, mem { repo.dexScan(req.max, req.all, req.from, req.to) })
        }
        is QueryRequest.NativeFind -> {
            val (repo, sid) = memoryRepo(req.pkg)
            val pattern = NativeMem.parseHex(req.hex)!!
            val (r, mods) = mem {
                val r = try { repo.nativeFind(pattern, req.module, req.max, req.from, req.to, req.after) }
                    catch (e: MemoryException) { if (e.status == 6) throw QueryException(e.message ?: "búsqueda inválida") else throw e }
                r to repo.modules()
            }
            NativeMem.findJson(sid, r, mods)
        }
        is QueryRequest.ClassDump -> {
            val (repo, _) = memoryRepo(req.pkg)
            val (handle, total) = mem(agentMsg = true) { repo.classDump(req.classSig, req.listing) }
            "{\"handle\":$handle,\"total\":$total}"
        }
        is QueryRequest.Classes -> {
            val (repo, sid) = memoryRepo(req.pkg)
            if (req.annotated != null && !req.inApp) throw QueryException("--annotated exige --in-app: recorre las clases del loader de la app")
            val mode = if (req.all) 5 else if (req.implements != null) 0 else if (req.assignableTo != null) 2 else if (req.declares != null) 3 else if (req.annotated != null) 4 else if (req.nameContains != null) 6 else 1
            val query = if (req.all) "" else req.implements ?: req.assignableTo ?: req.declares ?: req.annotated ?: req.nameContains ?: req.returns!!
            val r = mem { repo.classes(mode, query, req.inApp, req.from, req.max) }
            NativeMem.classesJson(sid, r, req.annotated != null)
        }
        is QueryRequest.NativeHookSet -> {
            // Gancho = intervención (parchea código de la app): mismo permiso que la fase 7 (el agente lo re-enfuerza).
            if (!runBlocking { com.lordmacu.inspector.store.InspectorSettings.getInstance(context).intervene(req.pkg).first() })
                throw QueryException("Esta app no tiene permiso de intervenir: actívalo con `iv ${req.pkg} allow on` y relánzala")
            val cfg = com.lordmacu.inspector.memory.NativeHookConfig(req.module, req.loc, req.dump, req.hw, req.maxHits, req.all).clamped()
            cfg.error()?.let { throw QueryException(it) }
            // Con sesión viva se arma ya y solo si salió bien se guarda (un fallo no deja un spec que reaparezca en cada lanzamiento); sin sesión se guarda y se arma al relanzar.
            val nhNew = nativeHookConfigs(req.pkg).none { it.key == cfg.key }
            if (nhNew && nativeHookConfigs(req.pkg).size >= com.lordmacu.inspector.memory.NativeHookConfigStore.MAX)
                throw QueryException("Ya hay ${com.lordmacu.inspector.memory.NativeHookConfigStore.MAX} ganchos nativos guardados (el tope): quita uno con clear")
            val save = { synchronized(cfgLock) { saveNativeHookConfigs(req.pkg, nativeHookConfigs(req.pkg).filter { it.key != cfg.key } + cfg) } }
            if (liveRecording(req.pkg) == null) NativeMem.hookSavedJson(save())
            else {
                val (repo, sid) = memoryRepo(req.pkg)
                // --hw necesita paranoid bajo; queda fijado (las bajas de vigilancias state --hw no lo restauran) hasta que el daemon sale
                if (req.hw) com.lordmacu.inspector.daemon.DaemonClient.pinPerf()
                val r = mem(agentMsg = true) { repo.nativeHookSet(req.module, req.loc, req.maxHits, req.dump, req.hw, req.all) }
                NativeMem.hookSetJson(sid, r.id, r.address, r.desc, save())
            }
        }
        is QueryRequest.NativeHookClear -> {
            if (req.id < 0) {  // all: vacía los specs guardados y, si hay sesión, los ganchos vivos
                synchronized(cfgLock) { saveNativeHookConfigs(req.pkg, emptyList()) }
                if (liveRecording(req.pkg) == null) "{\"sessionId\":null,\"cleared\":0}"
                else { val (repo, sid) = memoryRepo(req.pkg); NativeMem.hookClearJson(sid, mem(agentMsg = true) { repo.nativeHookClear(0xFFFF) }) }
            } else {  // un id es una ranura viva; los specs guardados se quitan con `clear all`
                val (repo, sid) = memoryRepo(req.pkg)
                NativeMem.hookClearJson(sid, mem(agentMsg = true) { repo.nativeHookClear(req.id) })
            }
        }
        is QueryRequest.NativeHookList -> {
            val (repo, sid) = memoryRepo(req.pkg)
            NativeMem.hookListJson(sid, mem { repo.nativeHookList() })
        }
        is QueryRequest.Heap -> {
            val (repo, sid) = memoryRepo(req.pkg)
            MemoryJson.heap(sid, req.cls, mem {
                try { repo.find(req.cls, req.max, req.sub) }
                catch (e: MemoryException) { if (e.status == 3) throw QueryException("La clase ${req.cls} no está cargada en la app (escríbela completa, con su paquete)") else throw e }
            })
        }
        is QueryRequest.Object -> {
            val (repo, sid) = memoryRepo(req.pkg)
            mem(openingField = req.field != null) {
                suspend fun open(h: Long) = repo.open(h, req.field, req.from).let { MemoryJson.opened(sid, it.value, it.truncated, it.pauseNs) }
                if (req.handle != null) open(req.handle)
                else {
                    val o = repo.find(req.cls!!, 1, false, req.hash).objects.firstOrNull()
                        ?: throw QueryException("No hay un objeto de esa clase con ese hash: puede haberse liberado, o el hash está en decimal (usa el hashHex)")
                    if (req.field == null && req.from == 0) MemoryJson.opened(sid, o, false, 0) else open(o.handle)
                }
            }
        }
        is QueryRequest.Referrers -> {
            val (repo, sid) = memoryRepo(req.pkg)
            mem { repo.referrers(req.handle) }.let { MemoryJson.refs(sid, it.value, it.truncated, it.pauseNs) }
        }
        is QueryRequest.Pin -> {
            val (repo, sid) = memoryRepo(req.pkg)
            val n = mem { repo.pin(if (req.on) 1 else if (req.handle == 0L) 3 else 2, req.handle) }
            "{\"sessionId\":$sid,\"pinned\":${req.on},\"handle\":${if (req.handle == 0L) "null" else req.handle.toString()},\"count\":$n}"
        }
        is QueryRequest.ReadHandle -> {
            val (repo, sid) = memoryRepo(req.pkg)
            MemoryJson.handleRead(sid, req.handle, mem { repo.readHandle(req.handle, req.offset, req.len) }, req.enc)
        }
        is QueryRequest.Alloc -> {
            val (repo, sid) = memoryRepo(req.pkg)
            MemoryJson.alloc(sid, mem(req.seconds * 1000L + MEM_TIMEOUT_MS) { repo.alloc(req.seconds, req.every, emptyFlow()) })
        }
        is QueryRequest.Statics -> {
            val (repo, sid) = memoryRepo(req.pkg)
            mem(openingField = req.field != null) {
                val r = repo.statics(req.cls)
                // una vista por classloader: con --field se abre la inicializada (o la primera)
                if (req.field == null) MemoryJson.statics(sid, r.objects, r.truncated, r.pauseNs)
                else {
                    val v = r.objects.firstOrNull { it.size and 4L != 0L } ?: r.objects.firstOrNull()
                        ?: throw QueryException("La clase ${req.cls} no está cargada en la app")
                    repo.open(v.handle, req.field).let { MemoryJson.opened(sid, it.value, it.truncated, it.pauseNs) }
                }
            }
        }
        is QueryRequest.HeapText -> {
            val (repo, sid) = memoryRepo(req.pkg)
            val where = buildSet {
                if (req.where and 1 != 0) add(TextTarget.STRING)
                if (req.where and 2 != 0) add(TextTarget.CHARS)
                if (req.where and 4 != 0) add(TextTarget.BYTES)
            }
            MemoryJson.text(sid, mem { repo.searchText(req.pattern, req.hex, req.ignoreCase, where, req.max, req.after) })
        }
        is QueryRequest.Capture -> capture(req)
        is QueryRequest.CapturePredicate -> capturePredicate(req)
        is QueryRequest.CaptureClear -> captureClear(req)
        is QueryRequest.Captures -> {
            val (repo, sid) = captureRepo(req.pkg, req.session)
            val installed = if (req.method != null) repo.installedHookNames() else emptyList()
            val res = req.method?.let { resolveCaptureHooks(req.pkg, sid, it, installed, laxMatch = true, sigsOf = { names -> repo.recordedSigs(names) }) }
            val names = res?.names.orEmpty()
            val exact = installed.isNotEmpty()  // con ganchos instalados conocidos el filtro es por nombre exacto, sin prefijo
            val rows = if (req.text != null) repo.search(req.text, req.limit, req.before, names, exact) else repo.list(null, req.after, req.limit, names, exact)
            MemoryJson.captures(sid, rows, req.limit, res?.unverified.orEmpty())
        }
        is QueryRequest.CaptureOps -> {
            val (repo, sid) = captureRepo(req.pkg, req.session)
            val names = req.methods.flatMap { captureHookNames(req.pkg, sid, it) }
            MemoryJson.captureOps(sid, repo.ops(names, req.after, req.limit), req.bytes)
        }
        is QueryRequest.CaptureGet -> {
            val (repo, sid) = captureRepo(req.pkg, req.session)
            MemoryJson.captureGet(sid, repo.get(req.id) ?: throw QueryException("no existe la captura ${req.id} en la sesión $sid"))
        }
    }.toByteArray()

    // ------------------------------------------------------------------ API para la PC (fase 9)

    /** Repo de la API de la sesión viva de [pkg] con sus nombres reales; sobrescribible en pruebas. */
    open fun apiRepo(pkg: String): Pair<ApiRepo, NameResolver> {
        val svc = service()
        val (mem, sid) = memoryRepo(pkg)
        val rpc = svc.rpc(pkg) ?: throw QueryException("sin conexión con el agente de $pkg: lánzala de nuevo con app-launch")
        val d = versions[pkg to sid]?.let { runCatching { svc.mappingFor(pkg, it) }.getOrNull() }
        val names = NameResolver.of(d)
        // el permiso se lee aquí (fuera de la corrutina) y vale para este pedido
        val allowed = runBlocking { com.lordmacu.inspector.store.InspectorSettings.getInstance(context).allowCall(pkg).first() }
        return ApiRepo(rpc, names, d, mem, { allowed }, { rpc.caps }) to names
    }

    private fun <T> apiRun(timeoutMs: Long, f: suspend () -> T): T = try {
        runBlocking { withTimeout(timeoutMs) { f() } }
    } catch (e: ApiException) {
        throw QueryException(e.message ?: "error de la API")
    } catch (e: MemoryException) {
        throw QueryException(e.message ?: "error de memoria")
    } catch (e: TimeoutCancellationException) {
        throw QueryException("tiempo agotado: la app no respondió")
    }

    /** `trace`, `events`, `net`, `net-get`, `get`, `methods` y `call`: JSON con claves en inglés y mensajes en español. */
    open fun api(req: QueryRequest.ApiQuery): ByteArray = when (req) {
        is QueryRequest.Get -> {
            val (repo, names) = apiRepo(req.pkg)
            ApiJson.get(apiRun(API_TIMEOUT_MS) { repo.get(req.target) }, names::cls)
        }
        is QueryRequest.Methods -> {
            val (repo, _) = apiRepo(req.pkg)
            ApiJson.methods(apiRun(API_TIMEOUT_MS) { repo.methods(req.cls, req.inherited) }, repo::realSig)
        }
        is QueryRequest.Call -> {
            val (repo, names) = apiRepo(req.pkg)
            // --observe: las capturas de ESA llamada, por su reqId (ver CallObserve); el id máximo se toma ANTES de llamar
            val observed = if (req.observe) captureRepo(req.pkg, null) else null
            val maxId = observed?.first?.latest(null, 1)?.firstOrNull()?.id ?: 0L
            val call = apiRun(req.timeoutMs + API_TIMEOUT_MS) {
                repo.call(req.target, JsonArgs.parse(req.args), req.on, req.onMain, req.timeoutMs, req.sig, req.newInst, req.pin, req.observe, req.construct)
            }
            val out = ApiJson.call(call, names::cls)
            if (observed == null) out else out.dropLast(1) + observedJson(observed.first, observed.second, call.reqId, maxId)
        }
        is QueryRequest.Trace -> trace(req)
        is QueryRequest.Events -> events(req)
        is QueryRequest.Net -> {
            val (store, info) = resolveSession(service(), req.pkg, req.session)
            val rows = netExchanges(store, info.id, req.pkg).filter { req.url == null || it.second.url.contains(req.url, ignoreCase = true) }
            val page = rows.takeLast(req.limit)
            ApiJson.nets(page.map { ApiJson.netRow(it.first, it.second) }, page.lastOrNull()?.first ?: 0L)
        }
        is QueryRequest.NetGet -> {
            val (store, info) = resolveSession(service(), req.pkg, req.session)
            val e = netExchanges(store, info.id, req.pkg).firstOrNull { it.first == req.id }
                ?: throw QueryException("no existe la petición ${req.id} en la sesión ${info.id} (usa net para ver los ids)")
            // Fijadas o que casan una regla: sin recorte de cuerpo (retención completa); el resto respeta --max-body.
            val kept = req.id in netKeep.pins(req.pkg, info.id) || netKeep.matches(req.pkg, e.second.url)
            ApiJson.netGet(e.first, e.second, if (kept) NetLimits.MAX_BODY else req.maxBody)
        }
        is QueryRequest.NetPin -> {
            val (store, info) = resolveSession(service(), req.pkg, req.session)
            if (req.on && netExchanges(store, info.id, req.pkg).none { it.first == req.id })
                throw QueryException("no existe la petición ${req.id} en la sesión ${info.id} (usa net para ver los ids)")
            netKeep.setPin(req.pkg, info.id, req.id, req.on)
            "{\"id\":${req.id},\"session\":${info.id},\"pinned\":${req.on}}"
        }
        is QueryRequest.NetCaptureRule -> {
            when (req.op) {
                "add" -> netKeep.addRule(req.pkg, req.pattern!!)
                "clear" -> netKeep.clearRule(req.pkg, req.pattern)
            }
            "{\"captureRules\":${netKeep.rules(req.pkg).joinToString(",", "[", "]") { Json.quote(it) }}}"
        }
    }.toByteArray()

    private fun trace(req: QueryRequest.Trace): String {
        val end = System.currentTimeMillis() + API_SCAN_MS  // el descubrimiento de métodos también cuenta
        val svc = service()
        val (store, info) = resolveSession(svc, req.pkg, req.session)
        val sid = info.id
        val d: Deobfuscator? = runCatching { svc.mappingFor(req.pkg, info.versionName) }.getOrNull()
        val names = NameResolver.of(d)
        var keys: Set<Long>? = if (req.include.isEmpty()) null else runBlocking {
            req.include.flatMapTo(HashSet()) { TraceSearch.keysMatching(store, sid, TraceQuery(text = it), d).orEmpty() }
        }
        var matchKeys: Set<Long>? = null
        if (req.match != null) {
            // subcadena = regex escapada: así "Firma.firmar" casa clase.método (con keysMatching por texto solo casaría clase O método)
            val re = if (!req.matchRe) null else try { Regex(req.match, RegexOption.IGNORE_CASE) } catch (e: java.util.regex.PatternSyntaxException) {
                throw QueryException("regex inválida: ${e.description}")
            }
            // la subcadena literal no usa hilo ni plaza de regex: sigue funcionando con las plazas ocupadas
            matchKeys = try { runBlocking { TraceSearch.keysMatching(store, sid, TraceQuery(), d, re, end, literal = if (re == null) req.match else null).orEmpty() } } catch (e: com.lordmacu.inspector.store.SearchTimeout) {
                throw QueryException(e.message!!)
            }
            keys = keys?.intersect(matchKeys) ?: matchKeys
            if (keys.isEmpty()) return ApiJson.trace(emptyList(), req.after, false, emptyList(), 0)
        }
        var after = req.after
        if (req.sinceMs != null) {
            val db = store.readableDatabase
            val maxTs = db.rawQuery("SELECT MAX(ts) FROM events WHERE session_id=?", arrayOf("$sid")).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
            val first = db.rawQuery("SELECT MIN(seq) FROM events WHERE session_id=? AND ts>=?", arrayOf("$sid", "${maxTs - req.sinceMs * 1_000_000L}"))
                .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else Long.MAX_VALUE - 1 }
            after = maxOf(after, first - 1)
        }
        val rows = ArrayList<com.lordmacu.inspector.store.EventRow>()
        var scanned = after
        var done = false
        runBlocking {
            var first = true  // al menos un bloque aunque el descubrimiento haya gastado el presupuesto: así `next` siempre avanza
            while (rows.size < req.limit && !done && (first || System.currentTimeMillis() < end)) {
                first = false
                val page = TraceSearch.page(store, sid, TraceQuery(), keys, scanned, req.limit - rows.size)
                rows += page.rows; scanned = page.scannedUpTo; done = page.done
            }
        }
        val defs = store.methods(sid)
        val threads = store.threads(sid)
        val json = rows.mapNotNull { r ->
            when (val m = r.message) {
                is AgentMessage.Enter -> ApiJson.traceRow(
                    r.seq, m.ts, m.tid, threads[m.tid] ?: "", "enter", m.depth, methodName(defs[m.key], names),
                    m.args.map { TextFormat.value(it, names::cls) }, null, false, if (matchKeys != null) defs[m.key]?.sig else null,
                )
                is AgentMessage.Exit -> ApiJson.traceRow(
                    r.seq, m.ts, m.tid, threads[m.tid] ?: "", "exit", m.depth, methodName(defs[m.key], names),
                    null, TextFormat.value(m.value, names::cls), m.threw, if (matchKeys != null) defs[m.key]?.sig else null,
                )
                else -> null
            }
        }
        if (matchKeys == null) return ApiJson.trace(json, scanned, !done)
        // las MISMAS claves (intersectadas con include) que usan los eventos
        val ms = keys!!.mapNotNull { defs[it] }.map { methodName(it, names) to it.sig }.sortedWith(compareBy({ it.first }, { it.second }))
        return ApiJson.trace(json, scanned, !done, ms.take(50).map { "{\"method\":${Json.quote(it.first)},\"sig\":${Json.quote(it.second)}}" }, ms.size)
    }

    private fun methodName(def: AgentMessage.MethodDef?, names: NameResolver) = def?.let { names.method(it) } ?: "?"

    private fun events(req: QueryRequest.Events): String {
        val svc = service()
        val (store, info) = resolveSession(svc, req.pkg, req.session)
        val sid = info.id
        val names = NameResolver.of(runCatching { svc.mappingFor(req.pkg, info.versionName) }.getOrNull())
        val defs = store.hookDefs(sid)
        val out = ArrayList<String>()
        var cursor = req.after
        val end = System.currentTimeMillis() + API_SCAN_MS
        while (out.size < req.limit && System.currentTimeMillis() < end) {
            val page = store.hooks(sid, cursor, minOf(200, req.limit), req.category)
            if (page.isEmpty()) break
            for (r in page) {
                cursor = r.seq
                val def = defs[r.hook.hookId]
                if (req.category == null && def?.category == HookToNetChunk.CATEGORY) continue
                val h = r.hook
                val memcap = def?.category == "memcap"
                // memcap: el claro CRUDO (sin comillas ni \r\n escapados a mano): Json.quote ya lo escapa y export_postman lo parsea tal cual
                val raw = if (memcap) (h.values.singleOrNull() as? com.lordmacu.inspector.wire.WireValue.Str)?.text else null
                val text = raw ?: TextFormat.escape(TextFormat.special(def, h.values) ?: h.values.joinToString(" ") { TextFormat.value(it, names::cls) })
                val dir = if (memcap) (if (h.phase == 0) "req" else "resp") else null
                out += ApiJson.eventRow(r.seq, h.ts, h.tid, def?.category ?: "?", def?.name ?: "hook#${h.hookId}", text, dir)
                if (out.size >= req.limit) break
            }
        }
        return ApiJson.events(out, cursor)
    }

    /** Intercambios HTTP de la sesión (se rearman desde los ganchos `net`); el id es la posición en el reensamblado, estable entre llamadas. */
    private fun netExchanges(store: com.lordmacu.inspector.store.SessionStore, sid: Long, pkg: String): List<Pair<Long, HttpExchange>> {
        val defs = store.hookDefs(sid)
        val pins = netKeep.pins(pkg, sid)
        val rules = netKeep.rules(pkg)
        val ruleMatch = netKeep.matcher(rules)
        val keep: (NetEntry) -> Boolean = { e ->
            e.id in pins || (rules.isNotEmpty() && (e.item as? HttpExchange)?.url?.let(ruleMatch) == true)
        }
        val state = NetState(window = NET_API_WINDOW, keep = keep)
        var after = 0L
        val end = System.currentTimeMillis() + NET_SCAN_MS
        while (System.currentTimeMillis() < end) {
            val page = store.hooks(sid, after, 500, HookToNetChunk.CATEGORY)
            if (page.isEmpty()) break
            state.ingest(page, defs)
            after = page.last().seq
        }
        state.flushIdle()
        state.flushOpenGrpc()
        return state.entries.mapNotNull { (it.item as? HttpExchange)?.let { x -> it.id to x } }
    }

    // ---- Intervenir (fase 7): `bp`, `rule`, `net-rule`, `iv` sobre el InterventionRepo de la sesión viva ----

    /** Repositorio de intervención de la sesión viva de [pkg]; sobrescribible en pruebas. */
    open fun ivRepo(pkg: String): InterventionRepo =
        service().let { it.interventions(pkg) ?: throw QueryException(noLiveMsg(it.live.value[pkg], pkg)) }

    /** `Clase.método` real → lo que entiende el agente (con el mapping y los métodos vistos de la sesión); sobrescribible en pruebas. */
    open fun ivResolve(pkg: String, method: String, sig: String?): ResolvedMethod {
        val svc = service()
        val live = svc.live.value[pkg]?.takeIf { it.sessionId > 0 } ?: throw QueryException(noLiveMsg(svc.live.value[pkg], pkg))
        val store = svc.storeFor(pkg)
        val d = store.sessions().firstOrNull { it.id == live.sessionId }?.versionName?.let { runCatching { svc.mappingFor(pkg, it) }.getOrNull() }
        val seen = store.methods(live.sessionId).values.map { MethodRow(it.classSig, it.name, it.sig) }
        return try { MethodResolver.resolve(method, sig, d, seen) } catch (e: InterventionException) { throw QueryException(e.message ?: "método no válido") }
    }

    protected open fun nowMs(): Long = System.currentTimeMillis()

    private fun <T> iv(timeoutMs: Long = IV_TIMEOUT_MS, f: suspend () -> T): T = try {
        runBlocking { withTimeout(timeoutMs) { f() } }
    } catch (e: InterventionException) {
        throw QueryException(e.message ?: "error de intervención")
    } catch (e: TimeoutCancellationException) {
        throw QueryException("tiempo agotado: la app no respondió a la intervención")
    }

    private fun id(n: Int) = "{\"id\":$n}".toByteArray()
    private val cleared = { n: Int -> "{\"cleared\":$n}".toByteArray() }

    private val holdScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    open fun bp(req: QueryRequest.Bp): ByteArray {
        // set y clear-all se guardan aunque no haya sesión viva (se aplican al relanzar); el resto exige sesión.
        if (req.op == "set") {
            val cfg = com.lordmacu.inspector.intervene.BpConfig(req.method, req.sig, req.line, req.once, req.main, req.timeoutS, req.cond).clamped()
            cfg.error()?.let { throw QueryException(it) }
            // La acción automática (G3) solo viaja al breakpoint vivo; el spec guardado/pre-armado no la lleva. Sin sesión
            // viva rechazamos en vez de guardar en silencio (se vería "relaunch" y nunca dispararía).
            if (req.action != null && liveRecording(req.pkg) == null)
                throw QueryException("la acción del breakpoint requiere una sesión viva: lanza la app (app-launch/inspector_launch) y arma el bp con la app ya grabando")
            if (bpConfigs(req.pkg).let { cur -> cur.none { it.key == cfg.key } && cur.size >= com.lordmacu.inspector.intervene.BpConfigStore.MAX })
                throw QueryException("Ya hay ${com.lordmacu.inspector.intervene.BpConfigStore.MAX} puntos de parada guardados (el tope): quita uno con clear")
            val save = { synchronized(cfgLock) { saveBpConfigs(req.pkg, bpConfigs(req.pkg).filter { it.key != cfg.key } + cfg) } }
            // Con sesión viva se arma antes de guardar: si falla (método sin resolver…) no queda un spec que reaparezca en cada lanzamiento.
            return if (liveRecording(req.pkg) == null) "{\"id\":null,\"applied\":\"relaunch\",\"outOfLimit\":${save()}}".toByteArray()
            else {
                val m = ivResolve(req.pkg, req.method, req.sig)
                val bid = iv { ivRepo(req.pkg).addBreakpoint(BreakpointSpec(m.classSig, m.name, m.sig, req.line, req.once, req.main, req.timeoutS * 1000, req.cond, req.action)) }
                "{\"id\":$bid,\"applied\":\"now\",\"outOfLimit\":${save()}}".toByteArray()
            }
        }
        if (req.op == "clear" && req.id < 0) {  // vacía los specs guardados y, si hay sesión, los breakpoints vivos
            synchronized(cfgLock) { saveBpConfigs(req.pkg, emptyList()) }
            return if (liveRecording(req.pkg) == null) cleared(0) else cleared(iv { ivRepo(req.pkg).clearBreakpoints() })
        }
        val repo = ivRepo(req.pkg)
        return when (req.op) {
            "list" -> { runCatching { iv { repo.reapOnce() } }; "{\"breakpoints\":${InterventionJson.breakpoints(repo.state.value)},\"parked\":${InterventionJson.parkedList(repo.state.value, nowMs())}}".toByteArray() }
            "clear" -> { iv { repo.removeBreakpoint(req.id) }; cleared(req.id) }
            "hold" -> { iv { repo.hold(req.id) }; "{\"held\":${if (req.id < 0) "\"all\"" else req.id.toString()}}".toByteArray() }
            "resume" -> { iv { repo.resume(req.id, req.mode) }; "{\"resumed\":${if (req.id < 0) "\"all\"" else req.id.toString()}}".toByteArray() }
            "frame" -> {
                repo.holdQuiet(req.id, holdScope)   // inspeccionar renueva el plazo del hilo (sin esperar)
                val ls = iv { repo.frame(req.id, req.depth) }
                "{\"parkId\":${req.id},\"depth\":${req.depth},\"locals\":${ls.joinToString(",", "[", "]") {
                    "{\"name\":${Json.quote(it.name)},\"type\":${Json.quote(it.sig)},\"slot\":${it.slot},\"value\":${MemoryJson.value(it.value)},\"handle\":${it.handle}}"
                }}}".toByteArray()
            }
            "set-local" -> { iv { repo.setLocal(req.id, req.depth, req.slot, req.value!!) }; "{\"set\":true}".toByteArray() }
            "force-return" -> { iv { repo.forceReturn(req.id, req.value!!) }; "{\"forcedReturn\":${req.id}}".toByteArray() }
            else -> { // wait: respeta el permiso (no espera 60 s para negarse)
                iv { repo.requireGate() }
                // wait: el próximo hilo detenido (o uno que ya lo esté: así no se pierde la carrera con el aviso)
                val p = try {
                    runBlocking { withTimeoutOrNull(req.timeoutS * 1000L) { repo.state.first { it.parked.isNotEmpty() }.parked.values.first() } }
                } catch (e: InterventionException) { throw QueryException(e.message ?: "error de intervención") }
                if (p != null) repo.holdQuiet(p.parkId, holdScope)   // el que espera lo está mirando: renueva (sin esperar)
                if (p == null) "{\"parked\":null,\"timedOut\":true}".toByteArray() else "{\"parked\":${InterventionJson.parkedOne(p, nowMs())}}".toByteArray()
            }
        }
    }

    open fun rule(req: QueryRequest.Rule): ByteArray {
        val repo = ivRepo(req.pkg)
        return when (req.op) {
            "list" -> "{\"rules\":${InterventionJson.rules(repo.state.value)}}".toByteArray()
            "clear" -> { iv { repo.removeRule(req.id) }; cleared(req.id) }
            else -> {
                val m = ivResolve(req.pkg, req.method, req.sig)
                id(iv { repo.addRule(ValueRuleSpec(m.classSig, m.name, m.sig, if (req.op == "return") 0 else 1, req.argIndex, req.value!!, req.cond, req.once)) })
            }
        }
    }

    /** [input]: tras la línea siguen `bodyLen` bytes del cuerpo (solo con `--body-len`). */
    open fun netRule(req: QueryRequest.NetRule, input: InputStream): ByteArray {
        val repo = ivRepo(req.pkg)
        return when (req.op) {
            "list" -> "{\"netRules\":${InterventionJson.netRules(repo.state.value)}}".toByteArray()
            "clear" -> { iv { repo.removeNetRule(req.id) }; cleared(req.id) }
            else -> {
                val body = if (req.bodyLen > 0) {
                    val b = ByteArray(req.bodyLen.toInt()); var n = 0
                    while (n < b.size) { val r = input.read(b, n, b.size - n); if (r < 0) throw QueryException("cuerpo incompleto: llegaron $n de ${b.size} bytes"); n += r }
                    b
                } else (req.body ?: "").toByteArray(Charsets.UTF_8)
                val headers = req.headers.map { it.substringBefore(": ") to it.substringAfter(": ") }
                id(iv { repo.addNetRule(NetRuleSpec(req.method, req.pattern, req.status, headers, body, req.once)) })
            }
        }
    }

    open fun iv(req: QueryRequest.Iv, fromPc: Boolean = false): ByteArray = when (req.op) {
        "status" -> InterventionJson.state(ivRepo(req.pkg).also { it.refresh() }.state.value, nowMs()).toByteArray()
        "undo-all" -> { val r = ivRepo(req.pkg); iv { r.undoAll() }; "{\"undone\":true}".toByteArray() }  // siempre, con el permiso apagado también
        "allow" -> {
            val svc = service()
            iv { GrantGates.get(context).set(req.pkg, GrantKind.INTERVENE, req.on, fromPc) }
            val relaunch = req.on && svc.interventions(req.pkg)?.also { it.refresh() }?.state?.value?.pendingRelaunch == true
            "{\"allowed\":${req.on},\"relaunch\":$relaunch}".toByteArray()
        }
        else -> {
            val svc = service()
            svc.interventions(req.pkg)?.flush()
            val (store, info) = resolveSession(svc, req.pkg, req.session)
            InterventionJson.log(info.id, InterventionStore.log(store, info.id, req.after, req.limit)).toByteArray()
        }
    }

    private companion object { const val DIAG_DEADLINE_MS = 12_000L; const val MAX_PREDICATE = 64; const val MAX_LISTED = 150; const val MAX_PAGES = 50; const val GONE = "El objeto ya no existe (GC): fíjalo con pin o con call --pin (también se pierde si la app se reconectó)"; const val MEM_TIMEOUT_MS = 65_000L; const val MAX_EXC = 1000; const val STATE_WAIT_MS = 12_000L; const val MAX_FOLLOW = 500; const val FOLLOW_TIMEOUT_MS = 110_000L
        const val API_TIMEOUT_MS = 90_000L; const val API_SCAN_MS = 20_000L; const val NET_SCAN_MS = 30_000L; const val NET_API_WINDOW = 5_000
        const val CALL_ROWS = 200  // filas de una llamada observada que se leen (tope de CaptureStore.MAX_PAGE)
        const val IV_TIMEOUT_MS = 40_000L }

    // ---- state from-view (Task E): qué vigilar desde un RecyclerView vivo ----

    /** Vigila cada id; lo que el tope o la validación rechazan, o el agente no instaló, va a `skipped` con su motivo. */
    internal fun armCandidates(host: StateHost, pkg: String, ids: List<String>): Pair<List<String>, List<Pair<String, String>>> {
        val ok = ArrayList<String>(); val skipped = ArrayList<Pair<String, String>>()
        for (id in ids) try {
            val j = org.json.JSONObject(addWatch(host, pkg, StateWatch(id)))
            if (j.optString("applied") == "error") skipped += id to j.optString("status") else ok += id
        } catch (e: QueryException) { skipped += id to (e.message ?: "rechazada") }
        return ok to skipped
    }

    private fun fromView(req: QueryRequest.StateFromView): ByteArray {
        val cls = req.cls?.let { if (it.contains('.')) it else "androidx.recyclerview.widget.$it" } ?: FromView.RECYCLER
        val (repo, _) = memoryRepo(req.pkg)
        val r = mem {
            FromView.run(object : FromView.HeapSource {
                override suspend fun find(realClass: String, max: Int) =
                    try { repo.find(realClass, max, true).objects }
                    catch (e: MemoryException) { if (e.status == 3) throw QueryException("La clase $realClass no está cargada en la app (escríbela completa, con su paquete)") else throw e }
                override suspend fun open(handle: Long, index: Int?) = repo.open(handle, index).value
            }, cls)
        }
        val host = stateHost()
        var watched = emptyList<String>()
        var skipped = emptyList<Pair<String, String>>()
        var fw: String? = null
        if (req.watch) {
            armCandidates(host, req.pkg, r.candidates.map { it.field }.distinct()).let { watched = it.first; skipped = it.second }
            if (r.listAdapter && !host.config(req.pkg).frameworks) {
                fw = String(state(QueryRequest.StateFrameworks(req.pkg, true)))
            }
        }
        val hint = if (r.recyclers == 0) "no hay ningún $cls vivo: abre la pantalla con la lista y repite"
            else if (r.candidates.isEmpty()) "los adapters no tienen colecciones legibles sin llamar código: usa inspector_heap_find o inspector_object sobre el adapter" else null
        return FromView.json(r, watched, skipped, fw, hint).toByteArray()
    }
}
