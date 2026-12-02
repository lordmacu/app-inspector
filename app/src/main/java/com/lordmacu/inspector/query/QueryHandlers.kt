package com.lordmacu.inspector.query

import android.content.Context
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Retrace
import com.lordmacu.inspector.wire.WireValue
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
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
import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.memory.MemoryJson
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
    private val snapshotter: () -> UiSnapshotter?,
) {
    private fun service(): InspectorService =
        InspectorConnection.service.value ?: throw QueryException("el servicio del Inspector no está activo: abre la app Inspector")

    open fun ui(pkg: String): ByteArray {
        val snap = (snapshotter() ?: throw QueryException("el servicio de accesibilidad no está listo")).take(pkg)
            ?: throw QueryException("la app $pkg no está en pantalla")
        return UiTree.toJson(snap).toByteArray()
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
        return ("{\"id\":$id,\"ts\":${info.ts},\"screen\":${Json.quote(info.screen)},\"png\":${file.length()},\"truncated\":${snap.truncated},${info.note?.let { "\"note\":${Json.quote(it)}," } ?: ""}\"nodes\":" +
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

    /** Apariciones de un objeto (por hash o por el primer retorno de un método) en toda la sesión: las primeras [MAX_FOLLOW]. */
    open fun follow(pkg: String, session: Long?, hash: Int?, method: String?): ByteArray {
        val svc = service()
        val (store, info) = resolveSession(svc, pkg, session)
        val names = NameResolver.of(runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull())
        return followJson(store, info.id, names, hash, method)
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

    open fun launch(pkg: String, trace: Boolean): ByteArray {
        // Solo espera al enlace con el servicio: el arranque de la app sigue en el controlador (estado en `screen`/la burbuja).
        val bound = runBlocking { withTimeoutOrNull(5_000) { InspectorConnection.launch(context, pkg, trace); true } }
            ?: throw QueryException("el servicio del Inspector no respondió en 5 s")
        val state = (InspectorConnection.service.value?.live?.value?.get(pkg)?.state ?: SessionState.STARTING).name.lowercase()
        return "{\"pkg\":${Json.quote(pkg)},\"trace\":$trace,\"started\":$bound,\"state\":${Json.quote(state)}}".toByteArray()
    }

    // (pkg, sessionId) -> versionName de la sesión: evita una consulta SQL por pedido; el mapping ya lo cachea MappingStore (LRU de 2).
    private val versions = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, String>()

    /** Repo de memoria de la sesión viva de [pkg] y su id; sobrescribible en pruebas. La persistencia real la conecta 7b (hoy no guarda). */
    open fun memoryRepo(pkg: String): Pair<MemoryRepo, Long> {
        val svc = service()
        val live = svc.live.value[pkg]?.takeIf { it.sessionId > 0 && it.state == SessionState.RECORDING }
            ?: throw QueryException("sin sesión viva de $pkg: lánzala con app-launch y espera a que esté grabando")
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

    /** Nombres de gancho de las configuraciones de [method] (`Clase.método` reales; todas las sobrecargas); sin configuración, el nombre por defecto. */
    open fun captureHookNames(pkg: String, sessionId: Long, method: String): List<String> {
        val cls = method.substringBeforeLast('.'); val m = method.substringAfterLast('.')
        val host = captureHost()
        val names = CapturePlanner.planAll(host.configs(pkg), host.mapping(pkg, sessionId))
            .filter { it.first.realClass == cls && it.first.realMethod == m }
            .flatMap { (_, p) -> p.lines.map { it.split('|').getOrElse(4) { "" } } }.distinct()
        return names.ifEmpty { listOf(CaptureConfig(cls, m).hookName()) }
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
        val cfg = CaptureConfig(req.cls, req.method, req.sig, req.depth, req.copyThis, req.copyArgs, req.copyRet, req.rate ?: 20, on = !req.off).clamped()
        cfg.error()?.let { throw QueryException(it) }
        val all = host.configs(req.pkg)
        val isNew = all.none { it.key == cfg.key }
        val dropped = host.save(req.pkg, all.filter { it.key != cfg.key } + cfg)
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
        return "{\"sessionId\":${live?.sessionId ?: "null"},\"method\":${Json.quote(cfg.realClass + "." + cfg.realMethod)},\"sig\":${Json.quote(cfg.realSig)}," +
            "\"on\":${cfg.on},\"depth\":${cfg.depth},\"this\":${cfg.copyThis},\"args\":${cfg.copyArgs},\"ret\":${cfg.copyRet},\"rate\":${cfg.perSec}," +
            "\"applied\":${Json.quote(if (sent) "now" else "relaunch")},\"lines\":${plan.lines.joinToString(",", "[", "]") { Json.quote(it) }},\"reason\":${Json.quote(plan.reason)}," +
            "\"outOfLimit\":$dropped,\"state\":${Json.quote(state)},\"hooks\":$hooksJson}"
    }

    /** Corre una consulta de memoria con tope de [timeoutMs] y errores en español (agente sin memoria, ocupado, tiempo agotado). */
    private fun <T> mem(timeoutMs: Long = MEM_TIMEOUT_MS, openingField: Boolean = false, f: suspend () -> T): T = try {
        runBlocking { withTimeout(timeoutMs) { f() } }
    } catch (e: MemoryException) {
        throw QueryException(when {
            e.status == 6 && openingField -> "No se puede abrir ese campo: es primitivo, String o null, o el índice no existe"
            e.status == 3 -> GONE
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
    open fun memory(req: QueryRequest.MemoryQuery): ByteArray = when (req) {
        is QueryRequest.HeapHisto -> {
            val (repo, sid) = memoryRepo(req.pkg)
            val h = mem { repo.histo(req.top) }
            MemoryJson.histo(sid, h.pauseNs, h.objects, h.bytes, h.rows)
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
            MemoryJson.text(sid, mem { repo.searchText(req.pattern, req.hex, req.ignoreCase, where, req.max) })
        }
        is QueryRequest.Capture -> capture(req)
        is QueryRequest.Captures -> {
            val (repo, sid) = captureRepo(req.pkg, req.session)
            val names = req.method?.let { captureHookNames(req.pkg, sid, it) }.orEmpty()
            val rows = if (req.text != null) repo.search(req.text, req.limit, req.before, names) else repo.list(null, req.after, req.limit, names)
            MemoryJson.captures(sid, rows, req.limit)
        }
        is QueryRequest.CaptureGet -> {
            val (repo, sid) = captureRepo(req.pkg, req.session)
            MemoryJson.captureGet(sid, repo.get(req.id) ?: throw QueryException("no existe la captura ${req.id} en la sesión $sid"))
        }
    }.toByteArray()

    // ---- Intervenir (fase 7): `bp`, `rule`, `net-rule`, `iv` sobre el InterventionRepo de la sesión viva ----

    /** Repositorio de intervención de la sesión viva de [pkg]; sobrescribible en pruebas. */
    open fun ivRepo(pkg: String): InterventionRepo =
        service().interventions(pkg) ?: throw QueryException("sin sesión viva de $pkg: lánzala con app-launch y espera a que esté grabando")

    /** `Clase.método` real → lo que entiende el agente (con el mapping y los métodos vistos de la sesión); sobrescribible en pruebas. */
    open fun ivResolve(pkg: String, method: String, sig: String?): ResolvedMethod {
        val svc = service()
        val live = svc.live.value[pkg]?.takeIf { it.sessionId > 0 } ?: throw QueryException("sin sesión viva de $pkg: lánzala con app-launch y espera a que esté grabando")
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

    open fun bp(req: QueryRequest.Bp): ByteArray {
        val repo = ivRepo(req.pkg)
        return when (req.op) {
            "set" -> {
                val m = ivResolve(req.pkg, req.method, req.sig)
                id(iv { repo.addBreakpoint(BreakpointSpec(m.classSig, m.name, m.sig, req.line, req.once, req.main, req.timeoutS * 1000, req.cond)) })
            }
            "list" -> "{\"breakpoints\":${InterventionJson.breakpoints(repo.state.value)},\"parked\":${InterventionJson.parkedList(repo.state.value, nowMs())}}".toByteArray()
            "clear" -> { iv { repo.removeBreakpoint(req.id) }; cleared(req.id) }
            "resume" -> { iv { repo.resume(req.id, req.mode) }; "{\"resumed\":${if (req.id < 0) "\"all\"" else req.id.toString()}}".toByteArray() }
            "frame" -> {
                val ls = iv { repo.frame(req.id, req.depth) }
                "{\"parkId\":${req.id},\"depth\":${req.depth},\"locals\":${ls.joinToString(",", "[", "]") {
                    "{\"name\":${Json.quote(it.name)},\"type\":${Json.quote(it.sig)},\"slot\":${it.slot},\"value\":${MemoryJson.value(it.value)},\"handle\":${it.handle}}"
                }}}".toByteArray()
            }
            "set-local" -> { iv { repo.setLocal(req.id, req.depth, req.slot, req.value!!) }; "{\"set\":true}".toByteArray() }
            else -> { // wait: respeta el permiso (no espera 60 s para negarse)
                iv { repo.requireGate() }
                // wait: el próximo hilo detenido (o uno que ya lo esté: así no se pierde la carrera con el aviso)
                val p = try {
                    runBlocking { withTimeoutOrNull(req.timeoutS * 1000L) { repo.state.first { it.parked.isNotEmpty() }.parked.values.first() } }
                } catch (e: InterventionException) { throw QueryException(e.message ?: "error de intervención") }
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

    open fun iv(req: QueryRequest.Iv): ByteArray = when (req.op) {
        "status" -> InterventionJson.state(ivRepo(req.pkg).also { it.refresh() }.state.value, nowMs()).toByteArray()
        "undo-all" -> { val r = ivRepo(req.pkg); iv { r.undoAll() }; "{\"undone\":true}".toByteArray() }  // siempre, con el permiso apagado también
        "allow" -> {
            val svc = service()
            iv { svc.setIntervene(req.pkg, req.on) }
            svc.interventions(req.pkg)?.logAllowChange(req.on)
            val relaunch = req.on && svc.interventions(req.pkg)?.also { it.refresh() }?.state?.value?.pendingRelaunch == true
            "{\"allowed\":${req.on},\"relaunch\":$relaunch}".toByteArray()
        }
        else -> {
            val svc = service()
            val (store, info) = resolveSession(svc, req.pkg, req.session)
            InterventionJson.log(info.id, InterventionStore.log(store, info.id, req.after, req.limit)).toByteArray()
        }
    }

    private companion object { const val IV_TIMEOUT_MS = 40_000L; const val GONE = "El objeto ya no está disponible (se liberó o la app se reconectó); vuelve a buscarlo"; const val MEM_TIMEOUT_MS = 65_000L; const val MAX_EXC = 1000; const val MAX_FOLLOW = 500; const val FOLLOW_TIMEOUT_MS = 110_000L }
}
