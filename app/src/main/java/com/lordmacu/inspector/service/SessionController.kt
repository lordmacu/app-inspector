package com.lordmacu.inspector.service

import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CapturePlanner
import com.lordmacu.inspector.daemon.InspectorDaemon
import com.lordmacu.inspector.mapping.AsyncHookPlanner
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.FilterTranslator
import com.lordmacu.inspector.mapping.Plan
import com.lordmacu.inspector.mapping.ScreenHookPlanner
import com.lordmacu.inspector.intervene.BpConfig
import com.lordmacu.inspector.intervene.BreakpointSpec
import com.lordmacu.inspector.intervene.InterventionException
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.MethodResolver
import com.lordmacu.inspector.state.StateConfig
import com.lordmacu.inspector.state.NativeSpec
import com.lordmacu.inspector.state.StatePlan
import com.lordmacu.inspector.state.StatePlanner
import com.lordmacu.inspector.state.StatePresets
import com.lordmacu.inspector.state.StateReturnPlanner
import com.lordmacu.inspector.state.StateWatch
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.SessionStoreTooNewException
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.HookAddResult
import com.lordmacu.inspector.wire.ProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import com.lordmacu.inspector.ui.NameResolver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import java.io.IOException

interface AgentLink {
    fun send(frame: ByteArray)
    fun messages(): Flow<AgentMessage>
    fun close()
}

private class LaunchFailure(msg: String) : Exception(msg)

/** Orquesta lanzamientos: dueño de `capturing` y del ciclo STARTING/RECORDING/ENDED/FAILED. */
class SessionController(
    private val scope: CoroutineScope,
    private val recorder: SessionRecorder,
    private val resolve: suspend (String) -> Pair<String, FilterSet>,
    /** (pkg, trace, include, exc, archivo de arranque o null, nativeTls, traceMain, memCap, late, procs, webviewDbg) → respuesta del daemon `ok <pid>[ procs-ignored]`. */
    private val daemonLaunch: (String, Boolean, List<String>, Int, String?, Boolean, Boolean, String, Boolean, List<String>, Boolean) -> Result<String>,
    private val connect: (Int) -> AgentLink,
    /** Si viene, sustituye a [connect] y recibe también el paquete (para verificar el uid del socket). */
    private val connectApp: ((String, Int) -> AgentLink)? = null,
    /** Modo de excepciones del agente para esa app (0/1/2). */
    private val excMode: suspend (String) -> Int = { 1 },
    /** ¿La app permite llamar métodos desde la PC? Va como `allow call` en el archivo de arranque. */
    private val allowCall: suspend (String) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val newBrake: () -> AutoBrake = { AutoBrake() },
    /** true si la app sigue viva y su @inspector.<pid> acepta conexiones (bloqueante, corto). */
    /** (paquete, pid): el paquete permite verificar el uid del socket (un impostor en @inspector.<pid> no debe simular que la app vive). */
    private val probe: (String, Int) -> Boolean = { _, _ -> false },
    /** mapping.txt de R8 de esa versión (null = sin mapping). Puede lanzar: se avisa y se sigue con nombres reales. */
    private val mapping: (String, String) -> Deobfuscator? = { _, _ -> null },
    /** Configuraciones de captura de objetos de esa app (nombres reales). */
    private val captureConfigs: (String) -> List<CaptureConfig> = { emptyList() },
    /** Ganchos nativos y puntos de parada pre-armados de esa app (se arman en el arranque). */
    private val nativeHookConfigs: (String) -> List<com.lordmacu.inspector.memory.NativeHookConfig> = { emptyList() },
    private val bpConfigs: (String) -> List<com.lordmacu.inspector.intervene.BpConfig> = { emptyList() },
    /** Permiso de intervenir de esa app (ajuste `intervene:<pkg>`), leído al lanzar. */
    private val allowIntervene: suspend (String) -> Boolean = { false },
    /** Almacén de sesiones de esa app (para el registro de intervención); null = sin repositorio de intervención. */
    private val storeFor: ((String) -> SessionStore)? = null,
    /** Vigilancias de estado de esa app (nombres reales). */
    private val stateConfig: (String) -> StateConfig = { StateConfig() },
    /** `perf on` del daemon: baja perf_event_paranoid; hace falta antes de un watchpoint de hardware nativo. */
    private val perfOn: () -> Result<Unit> = { Result.success(Unit) },
    /** `perf off` del daemon: devuelve perf_event_paranoid al quitar el último watchpoint de hardware nativo. */
    private val perfOff: () -> Result<Unit> = { Result.success(Unit) },
    /** `perf on` fijado (native-hook --hw): para los ganchos nativos hw pre-armados, que arrancan antes de poder pedirlo en vivo. */
    private val pinPerf: () -> Result<Unit> = { Result.success(Unit) },
    /** Espera base entre reenvíos del HOOKS_ADD de los presets mientras queden pendientes (inyectable en tests). */
    private val fwRefreshMs: Long = 2_000,
    /** `agents` del daemon: (pid, proceso) de los procesos de la app que ya tienen agente (para grabar los hijos de `procs`). */
    private val childAgents: (String) -> List<Pair<Int, String>> = { emptyList() },
    /** Cuánto se espera a que un hijo de `procs` tenga agente (el daemon lo vigila 180 s: puede spawnear al dar Play). */
    private val childWaitMs: Long = 180_000,
    private val childPollMs: Long = 1_000,
) {
    private val reqIds = java.util.concurrent.atomic.AtomicInteger(0)

    private val lock = Any()
    private val gens = HashMap<String, Int>()
    private val jobs = HashMap<String, Job>()
    private val links = HashMap<String, AgentLink>()
    private val versions = HashMap<String, String>()
    private val brakes = HashMap<String, AutoBrake>()
    private val pids = HashMap<String, Int>()
    private val rpcs = HashMap<String, AgentRpc>()
    private val ivAllow = HashMap<String, Boolean>()
    private val ivRepos = HashMap<String, InterventionRepo>()
    // por conexión: manda un gancho de captura NUEVO al agente ya conectado (true = enviado)
    private val capAdders = HashMap<String, (CaptureConfig) -> Boolean>()
    // por conexión: agrega/quita vigilancias de estado en vivo (null/false = sin conexión grabando)
    private val stateAdders = HashMap<String, suspend (StateWatch) -> StateLive?>()
    private val stateRemovers = HashMap<String, suspend (String) -> Boolean>()
    // por conexión: enciende/apaga los contenedores estándar en vivo (resumen; null = sin conexión grabando)
    private val stateFws = HashMap<String, suspend (Boolean) -> String?>()
    // watchpoints de hardware nativos vivos de todas las apps ("pkg|clave"): paranoid baja con el primero y vuelve con el último
    private val perfMutex = kotlinx.coroutines.sync.Mutex()
    private val hwWatches = HashSet<String>()
    private var perfIsOn = false

    /** Registra el watchpoint y baja paranoid si nadie lo había hecho; devuelve el error de `perf on` o null. */
    private suspend fun hwAcquire(id: String): String? = perfMutex.withLock {
        hwWatches += id
        // si falla no queda perfIsOn: el siguiente hw lo reintenta
        if (perfIsOn) null else withContext(Dispatchers.IO) { perfOn() }.fold({ perfIsOn = true; null }, { it.message ?: "error" })
    }

    /** Quita los watchpoints que cumplan [match]; si no queda ninguno, `perf off` (si falla, cualquier release posterior lo reintenta). */
    private suspend fun hwRelease(match: (String) -> Boolean) = perfMutex.withLock {
        hwWatches.removeAll(match)
        if (hwWatches.isNotEmpty() || !perfIsOn) return@withLock
        withContext(Dispatchers.IO) { perfOff() }.onSuccess { perfIsOn = false }
    }

    private val _live = MutableStateFlow<Map<String, LiveSession>>(emptyMap())
    val live: StateFlow<Map<String, LiveSession>> = _live

    private fun update(gen: Int, pkg: String, f: (LiveSession?) -> LiveSession) = synchronized(lock) {
        if (gens[pkg] == gen) _live.update { it + (pkg to f(it[pkg])) }
    }

    private fun fail(gen: Int, pkg: String, msg: String) = update(gen, pkg) {
        (it ?: LiveSession(pkg, 0, 0, 0, false)).copy(state = SessionState.FAILED, error = msg, memCaps = 0, ivCaps = 0, stateWatches = emptyMap(), stateFrameworks = null)
    }

    private fun disconnected(gen: Int, pkg: String, pid: Int, msg: String) = update(gen, pkg) {
        (it ?: LiveSession(pkg, 0, 0, 0, false)).copy(state = SessionState.DISCONNECTED, error = msg, capturing = false, pid = pid, memCaps = 0, ivCaps = 0, stateWatches = emptyMap(), stateFrameworks = null)
    }

    /** Una sesión por lanzamiento; relanzar la misma app cierra la anterior. */
    fun launch(pkg: String, traceFromStart: Boolean, traceMain: Boolean = false, nativeTls: Boolean = false, memCap: String = "", late: Boolean = false, procs: List<String> = emptyList(), webviewDbg: Boolean = false) =
        start(pkg, traceFromStart, reconnectPid = null, traceMain = traceMain, nativeTls = nativeTls, memCap = memCap, late = late, procs = procs, webviewDbg = webviewDbg)

    /**
     * Tras reiniciarse el Inspector (su proceso murió con apps grabando): si [pkg] no tiene sesión en este
     * controlador y su agente sigue vivo en [pid], queda DISCONNECTED para ofrecer "Reconectar".
     */
    fun adoptOrphan(pkg: String, pid: Int, msg: String) = synchronized(lock) {
        if (pkg in jobs || _live.value[pkg] != null) return@synchronized
        val gen = (gens[pkg] ?: 0) + 1
        gens[pkg] = gen
        pids[pkg] = pid
        _live.update { it + (pkg to LiveSession(pkg, 0, 0, 0, false, SessionState.DISCONNECTED, error = msg, pid = pid)) }
    }

    /**
     * Vuelve a conectar con el agente de una app que sigue viva (sin relanzarla): nueva sesión, captura apagada
     * (el agente la apaga al perder al cliente). [pid] null = el último conocido para [pkg].
     */
    fun reconnect(pkg: String, pid: Int? = null) {
        val p = pid ?: synchronized(lock) { pids[pkg] } ?: return
        start(pkg, false, reconnectPid = p)
    }

    private fun start(pkg: String, trace: Boolean, reconnectPid: Int?, traceMain: Boolean = false, nativeTls: Boolean = false, memCap: String = "", late: Boolean = false, procs: List<String> = emptyList(), webviewDbg: Boolean = false) {
        val job: Job
        synchronized(lock) {
            val gen = (gens[pkg] ?: 0) + 1
            gens[pkg] = gen
            val prev = jobs[pkg]
            _live.update { it + (pkg to LiveSession(pkg, 0, 0, 0, trace, SessionState.STARTING, pid = reconnectPid ?: 0)) }
            job = scope.launch(start = CoroutineStart.LAZY) { run(gen, pkg, trace, prev, reconnectPid, traceMain, nativeTls, memCap, late, procs, webviewDbg) }
            jobs[pkg] = job
        }
        job.start()
    }

    /** Enlace perdido: si la app sigue viva queda DISCONNECTED (se puede reconectar); si no, FAILED. */
    private fun lost(gen: Int, pkg: String, pid: Int, link: AgentLink?, msg: String) {
        runCatching { link?.close() }
        if (pid > 0 && runCatching { probe(pkg, pid) }.getOrDefault(false)) disconnected(gen, pkg, pid, msg) else fail(gen, pkg, msg)
    }

    private suspend fun run(gen: Int, pkg: String, trace: Boolean, prev: Job?, reconnectPid: Int?, traceMain: Boolean = false, nativeTls: Boolean = false, memCap: String = "", late: Boolean = false, procs: List<String> = emptyList(), webviewDbg: Boolean = false) {
        var link: AgentLink? = null
        var pid = reconnectPid ?: 0
        // Un solo emisor por conexión: los HOOKS_ADD (pantallas y luego capturas) salen en el orden en que se encolan.
        val outbox = kotlinx.coroutines.channels.Channel<() -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val sender = scope.launch { for (job in outbox) runCatching(job) }
        var capTimer: Job? = null
        var childJobs = emptyList<Job>()
        var childProcs = procs
        try {
            prev?.cancelAndJoin()
            val (version, filters) = resolve(pkg)
            synchronized(lock) { versions[pkg] = version }
            val notices = ArrayList<String>()
            val d = try { mapping(pkg, version) } catch (e: Exception) {
                notices += "No se pudo leer el mapping de R8 (${e.message}): se usan los nombres reales"; null
            } catch (e: OutOfMemoryError) {
                notices += "El mapping de R8 es demasiado grande: se usan los nombres reales"; null
            }
            // Pantallas (androidx) + corrutinas (async, fase 6): mismo archivo de arranque y mismo HOOKS_ADD. El plan de
            // pantallas se conserva aparte: el resumen "Pantallas: N instalados…" cuenta solo su porción (las async van al final).
            val screenPlan = ScreenHookPlanner.plan(d)
            val plan = AsyncHookPlanner.plan(d).let { a -> Plan(screenPlan.lines + a.lines, screenPlan.skipped + a.skipped) }
            // Capturas de objetos (nota: el archivo de arranque cuenta como mucho 256 ganchos en el agente, kLaunchMaxHooks; las que sobren se reponen con el HOOKS_ADD): planAll (real -> ofuscado, nombres únicos); las que no tienen línea quedan visibles con su motivo.
            val capPlans = try { CapturePlanner.planAll(captureConfigs(pkg), d) } catch (e: Exception) {
                notices += "No se pudieron leer las capturas de objetos (${e.message})"; emptyList()
            }
            val capLines = capPlans.flatMap { it.second.lines }
            val capNames = capLines.map { it.split('|').getOrElse(4) { "" } }
            val capInit = capPlans.filter { it.second.lines.isEmpty() }.associate { (c, p) -> c.hookName() to CaptureLive(state = 2, note = p.reason) }
            // Vigilancias de estado (real -> ofuscado). Los planes sin destino no se mandan: quedan visibles con su motivo.
            var stCfg = StateConfig()
            val allWatches = try { stateConfig(pkg).also { stCfg = it }.watches } catch (e: Exception) {
                notices += "No se pudieron leer las vigilancias de estado (${e.message})"; emptyList()
            }
            val statePlans = allWatches.filter { !it.isReturn }.map { it to (if (it.native) StatePlan(null) else StatePlanner.plan(it, d)) }
            // Vigilancias del valor de retorno (watch Clase.método@return): líneas de gancho `stateret` (como los contenedores).
            val returnPlans = allWatches.filter { it.isReturn }.map { it to StateReturnPlanner.plan(it, d) }
            val returnLines = returnPlans.mapNotNull { it.second.line }
            val returnKeys = returnPlans.filter { it.second.line != null }.map { it.first.key }
            val stateInit = statePlans.filter { !it.first.native && it.second.target == null }.associate { (w, p) -> w.key to StateLive(note = p.reason) } +
                returnPlans.associate { (w, p) -> w.key to StateLive(note = p.reason ?: "instalada") }
            val stateLines = statePlans.mapNotNull { (w, p) -> p.target?.let { StatePlanner.cfgLine(it, w.full) } }
            // Contenedores estándar (StateFlow/LiveData/Compose): solo con el interruptor de la app encendido; mismas líneas en el cfg y al conectar.
            val fwPlan = if (stCfg.frameworks) StatePresets.plan(d) else Plan(emptyList(), emptyList())
            val tr = FilterTranslator.toAgent(filters, d)
            if (tr.collapsed) notices += "Filtros resumidos por tamaño"
            val ivOn = runCatching { allowIntervene(pkg) }.getOrDefault(false)
            synchronized(lock) { ivAllow[pkg] = ivOn }
            // Pre-armados: solo con "Permitir intervenir" (el agente los re-enfuerza); si no, quedan guardados sin armar.
            val nhookCfgs = if (ivOn) runCatching { nativeHookConfigs(pkg).filter { it.cfgLine() != null } }.getOrDefault(emptyList()) else emptyList()
            val nhookLines = nhookCfgs.mapNotNull { it.cfgLine() }
            // Los bp van con el método ya resuelto a nombres del dex (como las capturas); el id de cada uno lo deriva el agente de su índice.
            val prearmBps = LinkedHashMap<Int, BreakpointSpec>()
            val bpLines = if (!ivOn) emptyList() else runCatching { bpConfigs(pkg) }.getOrDefault(emptyList()).mapNotNull { b ->
                val m = try { MethodResolver.resolve(b.method, b.sig, d, emptyList()) } catch (e: InterventionException) {
                    notices += "Punto de parada ${b.method} sin pre-armar: ${e.message}"; return@mapNotNull null
                }
                b.cfgLine(m)?.also { prearmBps[BpConfig.prearmId(prearmBps.size)] = b.spec(m) }
            }
            var cfgSent = false  // sin cfg (pasa de MAX_CFG_BYTES) el agente no arma nada: no se adoptan bp fantasma
            if (reconnectPid == null) {
                // Archivo de arranque (ganchos de pantalla y filtros ya traducidos): viaja en el pedido al daemon.
                val cfg = LaunchConfigWriter.text(plan.lines + capLines + fwPlan.lines + returnLines, tr.filters, allowIntervene = ivOn, allowCall = allowCall(pkg), watches = stateLines, frameworks = stCfg.frameworks, nativeHooks = nhookLines, breakpoints = bpLines)?.takeIf {
                    (it.toByteArray(Charsets.UTF_8).size <= InspectorDaemon.MAX_CFG_BYTES).also { ok ->
                        if (!ok) notices += "El archivo de arranque pasa de 256 KiB: los ganchos de androidx se piden al conectar; los ganchos nativos y puntos de parada pre-armados no se armaron"
                    }
                }
                cfgSent = cfg != null
                // Un gancho hw pre-armado necesita perf_event_paranoid bajo antes de que arranque la app.
                if (cfgSent && nhookCfgs.any { it.hw }) pinPerf().onFailure { notices += "No se pudo bajar perf_event_paranoid para los ganchos nativos hw pre-armados (${it.message})" }
                val reply = daemonLaunch(pkg, trace, filters.include, excMode(pkg), cfg, nativeTls, traceMain, memCap, late, procs, webviewDbg).getOrElse { throw LaunchFailure("daemon: ${it.message}") }
                pid = com.lordmacu.inspector.daemon.DaemonClient.parsePid(reply).getOrElse { throw LaunchFailure("daemon: $reply") }
                // late/packer: el daemon adjunta solo al principal y lo dice; sin esto se esperaría a los hijos en balde
                if (procs.isNotEmpty() && reply.trim().endsWith(" procs-ignored")) {
                    notices += "procs no se aplicó (adjuntar tardío por late o packer detectado): solo se graba el proceso principal"
                    childProcs = emptyList()
                }
            }
            synchronized(lock) { pids[pkg] = pid }
            val l = try { connectApp?.invoke(pkg, pid) ?: connect(pid) } catch (e: IOException) {
                throw LaunchFailure(if (reconnectPid != null) "reconectar: la app ya no está viva (${e.message})" else "connect: ${e.message}")
            }
            link = l
            synchronized(lock) { links[pkg] = l }
            l.send(Commands.filters(tr.filters.include, tr.filters.exclude))
            if (trace) l.send(Commands.start())
            // procs=: cada hijo se graba como otra sesión de la app en cuanto su agente aparece; viven lo que la sesión principal.
            val mainPid = pid
            childJobs = childProcs.map { proc -> scope.launch { recordChild(gen, pkg, proc, mainPid, version, trace, tr.filters, NameResolver.of(d)) } }
            update(gen, pkg) {
                (it ?: LiveSession(pkg, 0, 0, 0, trace)).copy(
                    state = SessionState.RECORDING, pid = pid, notice = notices.joinToString(" · ").ifEmpty { null }, captures = capInit, stateWatches = stateInit,
                )
            }
            var hooksReq = 0
            var capReq = 0
            var capSent = false  // AGENT_CAPS puede repetirse: las capturas se mandan una vez por conexión
            // [onlyPending]: solo las que aún no tienen estado (para el aviso de "sin respuesta").
            fun capState(onlyPending: Boolean = false, f: (String) -> CaptureLive) = update(gen, pkg) { cur ->
                (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c ->
                    c.copy(captures = c.captures + capNames.distinct().associateWith { n ->
                        if (onlyPending && c.captures[n]?.state != null) return@associateWith c.captures.getValue(n)
                        f(n).copy(omitted = c.captures[n]?.omitted ?: 0, trimmed = c.captures[n]?.trimmed ?: 0, stored = c.captures[n]?.stored ?: 0)
                    })
                }
            }
            // Un AgentRpc por conexión; comparte el contador de reqId con HOOKS_ADD.
            val rpc = AgentRpc({ l.send(it) }, scope, { reqIds.incrementAndGet().let { if (it == 0) reqIds.incrementAndGet() else it } })
            synchronized(lock) { rpcs[pkg] = rpc }
            val extraCaps = java.util.concurrent.ConcurrentHashMap<Int, List<String>>()
            // Pedidos vencidos sin respuesta: si el HOOKS_RESULT llega tarde todavía corrige el estado.
            val lateCaps = java.util.concurrent.ConcurrentHashMap<Int, List<String>>()
            val adder: (CaptureConfig) -> Boolean = add@{ cfg ->
                if (rpc.helloVersion < 3 || rpc.caps and AgentMessage.AgentCaps.CAPTURE == 0) return@add false
                val plan = CapturePlanner.planAll(captureConfigs(pkg), d).firstOrNull { it.first.key == cfg.key }?.second ?: return@add false
                val names = plan.lines.map { it.split('|').getOrElse(4) { "" } }.distinct()
                if (plan.lines.isEmpty()) {
                    update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c -> c.copy(captures = c.captures + (cfg.hookName() to CaptureLive(2, note = plan.reason))) } }
                    return@add false
                }
                val req = reqIds.incrementAndGet()
                extraCaps[req] = names
                update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c -> c.copy(captures = c.captures + names.associateWith { CaptureLive(null) }) } }
                val queued = outbox.trySend { l.send(Commands.hooksAdd(req, plan.lines)) }.isSuccess
                // Sin envío o sin HOOKS_RESULT en 10 s (como la tanda inicial) la captura no queda "pendiente" para siempre.
                val failNames = {
                    lateCaps[req] = names  // antes del remove: una respuesta intermedia no se pierde
                    if (extraCaps.remove(req) == null) lateCaps.remove(req) else { update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c ->
                        c.copy(captures = c.captures + names.associateWith { n -> c.captures[n]?.takeIf { it.state != null } ?: CaptureLive(2, note = NO_REPLY) })
                    } } }
                }
                if (!queued) failNames() else scope.launch { delay(capReplyTimeoutMs); failNames() }
                queued
            }
            synchronized(lock) { capAdders[pkg] = adder }
            // Una vigilancia: el STATE_WATCH del agente es idempotente (misma clase/campo/firma = mismo id), reenviarla es seguro.
            fun hwId(key: String) = "$pkg|$key"  // sin gen: al reconectar se vuelven a poner las mismas
            suspend fun watchNative(w: StateWatch): StateLive = try {
                val (mod, v) = NativeSpec.parse(w.target) ?: throw IllegalArgumentException("Especificación nativa inválida: ${w.target}")
                val hw = w.kind == "hw"
                val perfErr = if (hw) hwAcquire(hwId(w.key)) else null
                val warn = perfErr?.let { " (no se pudo bajar perf_event_paranoid: $it; el watchpoint puede fallar)" } ?: ""
                try {
                    val r = rpc.stateWatchNative(mod, v, w.len, hw, w.periodMs)
                    StateLive(r.watchId, "instalada$warn")
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    if (hw) hwRelease { it == hwId(w.key) }
                    StateLive(note = (e.message ?: "error") + warn)
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { StateLive(note = e.message ?: "error") }
            // El valor de retorno (stateret) viaja como un gancho dinámico: HOOKS_ADD con el motor dinámico (STATE_FW).
            fun returnLive(r: com.lordmacu.inspector.wire.HookAddResult?): StateLive = when (r?.state) {
                0 -> StateLive(r.hookId, "instalada")
                1 -> StateLive(r.hookId, "se armará al cargar su clase")
                3 -> StateLive(note = "línea de gancho inválida")
                else -> StateLive(note = "el método no existe en esta versión")
            }
            suspend fun watchReturn(w: StateWatch): StateLive {
                val line = StateReturnPlanner.plan(w, d).let { it.line ?: return StateLive(note = it.reason) }
                if (rpc.helloVersion < 3 || rpc.caps and AgentMessage.AgentCaps.STATE_FW == 0) return StateLive(note = AgentRpc.NEEDS_RELAUNCH_FW)
                return try { returnLive(rpc.hooksAdd(listOf(line)).firstOrNull()) }
                catch (e: CancellationException) { throw e } catch (e: Exception) { StateLive(note = e.message ?: "error") }
            }
            suspend fun watchOne(w: StateWatch, p: StatePlan): StateLive {
                if (w.isReturn) return watchReturn(w)
                if (w.native) return watchNative(w)
                val t = p.target ?: return StateLive(note = p.reason)
                return try {
                    val r = rpc.stateWatch(t.classSig, t.field, t.sig, w.initial, w.full)
                    StateLive(r.watchId, if (r.pending) "se armará al cargar su clase" else "instalada")
                } catch (e: CancellationException) { throw e } catch (e: Exception) { StateLive(note = e.message ?: "error") }
            }
            fun setState(k: String, v: StateLive?) = update(gen, pkg) { cur ->
                (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c ->
                    // Un fallo tardío (la conexión cayó con la consulta en vuelo) no repuebla lo que disconnected()/fail() vaciaron.
                    if (v != null && (c.state == SessionState.DISCONNECTED || c.state == SessionState.FAILED)) c
                    else c.copy(stateWatches = if (v == null) c.stateWatches - k else c.stateWatches + (k to v))
                }
            }
            // Caps reales del agente (las de un cliente temprano llegan en 0 antes de VMInit): un alta en esa ventana las espera;
            // si no, el rpc la rechaza y la reposición de las guardadas (foto del lanzamiento) no la incluye.
            val capsReady = CompletableDeferred<Unit>()
            val stateAdd: suspend (StateWatch) -> StateLive? = add@{ w ->
                if (synchronized(lock) { gens[pkg] } != gen) return@add null
                withTimeoutOrNull(CAPS_WAIT_MS) { capsReady.await() }
                watchOne(w, if (w.native || w.isReturn) StatePlan(null) else StatePlanner.plan(w, d)).also { setState(w.key, it) }
            }
            val stateRemove: suspend (String) -> Boolean = rm@{ key ->
                if (synchronized(lock) { gens[pkg] } != gen) return@rm false
                if (key.endsWith("@return")) { setState(key, null); return@rm false }  // sin baja en vivo: el gancho dinámico se va al relanzar
                val id = _live.value[pkg]?.stateWatches?.get(key)?.watchId
                if (id != null) try { rpc.stateUnwatch(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { return@rm false }
                setState(key, null)
                hwRelease { it == hwId(key) }
                true
            }
            var fwReq = 0
            var fwSkipped = 0
            var fwLines = emptyList<String>()
            var fwRefresh = 0  // reenvíos del HOOKS_ADD de los presets mientras queden pendientes (el resumen es una foto)
            var retReq = 0  // HOOKS_ADD de las vigilancias de retorno (idempotente; también repuebla al reconectar)
            fun setFw(text: String?) = update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).copy(stateFrameworks = text) }
            fun sendFw(lines: List<String>) {
                val req = reqIds.incrementAndGet().also { fwReq = it }
                outbox.trySend {
                    try { l.send(Commands.hooksAdd(req, lines)) } catch (e: Exception) { setFw("Contenedores: No se pudieron mandar los ganchos (${e.message})") }
                }
            }
            // 0xA1 y, si responde, el HOOKS_ADD de los presets (P24: en ese orden); apagar solo manda 0xA1 (el HOOKS_ADD es idempotente).
            val stateFw: suspend (Boolean) -> String? = fw@{ on ->
                if (synchronized(lock) { gens[pkg] } != gen) return@fw null
                withTimeoutOrNull(CAPS_WAIT_MS) { capsReady.await() }
                val fp = StatePresets.plan(d)
                val lines = fp.lines
                try { rpc.stateFrameworks(on) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    return@fw "Contenedores: ${e.message ?: "error"}".also { setFw(it) }
                }
                if (!on) { fwReq = 0; setFw(null); return@fw "Contenedores: apagados" }  // fwReq = 0: un resultado o reenvío tardío no lo repone
                fwSkipped = fp.skipped.size
                fwLines = lines
                fwRefresh = 0
                sendFw(lines)
                "Contenedores: activados"
            }
            synchronized(lock) { stateAdders[pkg] = stateAdd; stateRemovers[pkg] = stateRemove; stateFws[pkg] = stateFw }
            var stateSent = false  // AGENT_CAPS puede repetirse: las vigilancias se mandan una vez por conexión
            val brake = newBrake()
            synchronized(lock) { brakes[pkg] = brake }
            var ivSession = 0L
            // Un pre-armado puede detener un hilo antes de que exista el repositorio (nace al abrir la sesión): se guardan hasta entonces.
            val earlyIv = ArrayList<AgentMessage>()
            val onControl: (AgentMessage) -> Unit = { m ->
                if (m is AgentMessage.IvParked || m is AgentMessage.IvResumed || m is AgentMessage.IvEvent)
                    synchronized(lock) { ivRepos[pkg] ?: run { if (earlyIv.size < 32) earlyIv += m; null } }?.onMessage(m)
                if (m is AgentMessage.Hello) update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).copy(helloVersion = m.version) }
                if (rpc.onMessage(m) && m is AgentMessage.AgentCaps) {
                    update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).copy(memCaps = m.bits, ivCaps = m.bits and IV_CAPS_MASK) }
                    synchronized(lock) { ivRepos[pkg] }?.refresh()
                }
                // bits 0 = cliente temprano antes de VMInit (agent.cpp anuncia 0 y luego los reales): esperar a los reales
                if (m is AgentMessage.AgentCaps && m.bits != 0 && !stateSent) {
                    stateSent = true
                    capsReady.complete(Unit)
                    // En orden y con el rpc de esta conexión; sin bits 256/512 el rpc responde con la nota en español sin mandar nada.
                    if (stCfg.frameworks) scope.launch { stateFw(true) }
                    if (statePlans.any { it.first.native || it.second.target != null }) scope.launch {
                        for ((w, p) in statePlans) if (w.native || p.target != null) setState(w.key, watchOne(w, p))
                    }
                    // Retornos (stateret): HOOKS_ADD con el motor dinámico. Sin STATE_FW no hay motor: quedan guardados para el relanzamiento.
                    if (returnLines.isNotEmpty()) {
                        if (m.bits and AgentMessage.AgentCaps.STATE_FW != 0) {
                            val req = reqIds.incrementAndGet().also { retReq = it }
                            outbox.trySend { try { l.send(Commands.hooksAdd(req, returnLines)) } catch (e: Exception) {
                                for (k in returnKeys) setState(k, StateLive(note = "No se pudieron mandar los ganchos (${e.message})")) } }
                        } else for (k in returnKeys) setState(k, StateLive(note = AgentRpc.NEEDS_RELAUNCH_FW))
                    }
                }
                if (m is AgentMessage.AgentCaps && capLines.isNotEmpty()) {
                    // Las capturas se mandan tras las de pantalla, solo si el agente anunció el bit 64 (si no, hay que relanzar la app).
                    if (m.bits and AgentMessage.AgentCaps.CAPTURE != 0) {
                        if (!capSent) {
                            capSent = true
                            val req = reqIds.incrementAndGet().also { capReq = it }
                            outbox.trySend {
                                try { l.send(Commands.hooksAdd(req, capLines)) } catch (e: Exception) {
                                    capState { CaptureLive(2, note = "No se pudieron mandar las capturas: ${e.message}") }
                                }
                            }
                            // Sin HOOKS_RESULT a tiempo (agente ocupado o conexión caída) el estado no se queda en blanco.
                            capTimer = scope.launch { delay(capReplyTimeoutMs); capState(onlyPending = true) { CaptureLive(2, note = NO_REPLY) } }
                        }
                    } else capState { CaptureLive(2, note = NEEDS_RELAUNCH) }
                }
                when {
                    m is AgentMessage.HooksResult && (extraCaps.containsKey(m.reqId) || lateCaps.containsKey(m.reqId)) -> {
                        val names = (extraCaps.remove(m.reqId) ?: lateCaps.remove(m.reqId)).orEmpty()
                        val st = captureStates(m, names)
                        update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c ->
                            c.copy(captures = c.captures + names.associateWith { n -> CaptureLive(st[n] ?: 2, c.captures[n]?.omitted ?: 0, c.captures[n]?.trimmed ?: 0, c.captures[n]?.stored ?: 0) })
                        } }
                    }
                    m is AgentMessage.Hello && m.version < 3 && capLines.isNotEmpty() -> capState { CaptureLive(2, note = NEEDS_RELAUNCH) }
                    m is AgentMessage.HooksResult && capReq != 0 && m.reqId == capReq -> {
                        val st = captureStates(m, capNames)
                        capState { n -> CaptureLive(st[n] ?: 2) }
                    }
                    // HOOKS_ADD solo a agentes v3+ (los anteriores no lo entienden y cortarían la conexión).
                    m is AgentMessage.Hello && m.version >= 3 && plan.lines.isNotEmpty() -> {
                        val req = reqIds.incrementAndGet().also { hooksReq = it }
                        outbox.trySend {
                            // hooksAdd lanza IllegalArgumentException si el lote pasa de 64 KiB: sin HOOKS_RESULT, screenHooks quedaría vacío sin aviso.
                            try { l.send(Commands.hooksAdd(req, plan.lines)) } catch (e: Exception) {
                                update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).copy(screenHooks = "No se pudieron mandar los ganchos de pantalla: ${e.message}") }
                            }
                        }
                    }
                    m is AgentMessage.HooksResult && fwReq != 0 && m.reqId == fwReq -> {
                        setFw(hooksSummary(m, fwSkipped, "Contenedores", "no encontrado (sin mapping o la app no lo usa)", "no encontrados (sin mapping o la app no lo usa)"))
                        // Al conectar temprano (antes de Application.onCreate) ninguna clase de contenedor cargó aún: todo sale
                        // pendiente aunque luego se arme por ClassPrepare. Se repite el HOOKS_ADD (idempotente, sin recorrer
                        // clases) para que el resumen de state list refleje lo armado.
                        if (m.status == 0 && m.results.any { it.state == 1 } && fwRefresh < FW_REFRESHES) {
                            val req = m.reqId; val n = ++fwRefresh
                            scope.launch { delay(fwRefreshMs * n); if (fwReq == req) sendFw(fwLines) }
                        }
                    }
                    m is AgentMessage.HooksResult && retReq != 0 && m.reqId == retReq ->
                        m.results.forEachIndexed { i, r -> returnKeys.getOrNull(i)?.let { k -> setState(k, returnLive(r)) } }
                    m is AgentMessage.HooksResult && m.reqId == hooksReq -> {
                        // Solo la porción de pantallas: las líneas async.co.* van al final del mismo HOOKS_ADD y no son pantallas.
                        val text = hooksSummary(m.copy(results = m.results.take(screenPlan.lines.size)), screenPlan.skipped.size)
                        update(gen, pkg) { cur -> (cur ?: LiveSession(pkg, 0, 0, 0, trace)).copy(screenHooks = text) }
                    }
                    else -> Unit
                }
            }
            recorder.record(pkg, version, pid, l.messages(), onControl, NameResolver.of(d)) { s ->
                if (s.sessionId != 0L && s.sessionId != ivSession) {
                    ivSession = s.sessionId
                    storeFor?.let { sf ->
                        // Una sesión nueva empieza sin reglas: el repositorio es por sesión (y por conexión: usa este rpc).
                        val repo = InterventionRepo(rpc, sf(pkg), s.sessionId, { synchronized(lock) { ivAllow[pkg] } == true }, { rpc.caps }, clock)
                        if (reconnectPid == null && cfgSent) repo.adoptPrearmed(prearmBps)  // al reconectar el agente no recibió cfg
                        val early = synchronized(lock) {
                            if (gens[pkg] != gen) emptyList() else { ivRepos[pkg] = repo; earlyIv.toList().also { earlyIv.clear() } }
                        }
                        early.forEach(repo::onMessage)
                    }
                }
                // Los ganchos de captura (incl. `capp.`) nunca entran en eventCount (solo Enter/Exit): el freno no puede alimentarse de ellos.
                val rate = if (s.state == SessionState.RECORDING) brake.sample(clock(), s.eventCount + (s.dropped - s.hookDropped)) else null
                if (rate != null) {
                    // Demasiados eventos: se pausa la captura para que la app siga usable.
                    runCatching { l.send(Commands.stop()) }
                    update(gen, pkg) { cur -> s.copy(capturing = false, error = null, notice = AutoBrake.notice(rate), screenHooks = cur?.screenHooks, memCaps = cur?.memCaps ?: 0, helloVersion = cur?.helloVersion ?: 0, ivCaps = cur?.ivCaps ?: 0, captures = mergeCaps(cur?.captures, s.captures), stateWatches = cur?.stateWatches ?: emptyMap(), stateFrameworks = cur?.stateFrameworks) }
                } else {
                    update(gen, pkg) { cur -> s.copy(capturing = cur?.capturing ?: trace, error = null, notice = cur?.notice, screenHooks = cur?.screenHooks, memCaps = cur?.memCaps ?: 0, helloVersion = cur?.helloVersion ?: 0, ivCaps = cur?.ivCaps ?: 0, captures = mergeCaps(cur?.captures, s.captures), stateWatches = cur?.stateWatches ?: emptyMap(), stateFrameworks = cur?.stateFrameworks) }
                }
            }
            // Fin limpio del flujo: si la app sigue viva (el agente cortó al cliente), se puede reconectar.
            runCatching { l.close() }
            if (runCatching { probe(pkg, pid) }.getOrDefault(false)) disconnected(gen, pkg, pid, "el agente cerró la conexión")
        } catch (e: CancellationException) {
            throw e
        } catch (e: LaunchFailure) {
            fail(gen, pkg, e.message ?: "launch")
        } catch (e: SessionStoreTooNewException) {
            fail(gen, pkg, e.message ?: "base de sesiones más nueva")
        } catch (e: UnsupportedProtocolException) {
            fail(gen, pkg, e.message ?: "protocolo no soportado")
        } catch (e: ProtocolException) {
            lost(gen, pkg, pid, link, "protocol: ${e.message}")
        } catch (e: IOException) {
            lost(gen, pkg, pid, link, "io: ${e.message}")
        } catch (e: Throwable) {
            fail(gen, pkg, "error: ${e.message}")
        } finally {
            runCatching { link?.close() }
            outbox.close(); sender.cancel(); capTimer?.cancel(); childJobs.forEach { it.cancel() }
            synchronized(lock) {
                if (links[pkg] === link) links.remove(pkg)
                rpcs.remove(pkg)?.onDisconnected()
                ivRepos.remove(pkg)?.flush()
                capAdders.remove(pkg)
                if (gens[pkg] == gen) { stateAdders.remove(pkg); stateRemovers.remove(pkg); stateFws.remove(pkg) }
            }
            // Sin conexión: si la app sigue viva (DISCONNECTED) sus watchpoints siguen armados y la reconexión los repone;
            // si murió o se paró la sesión, se fueron con ella. Una sesión más nueva de la app es dueña de sus claves.
            val appGone = synchronized(lock) { gens[pkg] == gen && _live.value[pkg]?.state != SessionState.DISCONNECTED }
            if (appGone) scope.launch { hwRelease { it.startsWith("$pkg|") } }
        }
    }

    /**
     * Graba el proceso hijo [proc] (`procs=`) como otra sesión de [pkg] (su nombre lleva el proceso). Espera a que el daemon
     * le inyecte el agente (puede spawnear al dar Play), se conecta, manda los filtros y la traza como al principal y graba
     * hasta que se corte o se cancele la sesión principal. Los fallos quedan como aviso de la sesión principal.
     * shortcut: el hijo no tiene freno automático ni ganchos de pantalla/capturas/intervención (solo traza y eventos del agente); sumar si hace falta.
     */
    private suspend fun recordChild(gen: Int, pkg: String, proc: String, mainPid: Int, version: String, trace: Boolean, filters: FilterSet, names: NameResolver) {
        fun warn(msg: String) = update(gen, pkg) { cur ->
            (cur ?: LiveSession(pkg, 0, 0, 0, trace)).let { c -> c.copy(notice = listOfNotNull(c.notice, msg).joinToString(" · ")) }
        }
        val deadline = clock() + childWaitMs
        var cpid = 0
        while (cpid == 0) {
            cpid = runCatching { childAgents(pkg) }.getOrDefault(emptyList()).firstOrNull { it.second == proc && it.first != mainPid }?.first ?: 0
            if (cpid != 0) break
            if (clock() >= deadline) { warn("El proceso $proc no tuvo agente en ${childWaitMs / 1000} s: no se grabó"); return }
            delay(childPollMs)
        }
        val l = try { connectApp?.invoke(pkg, cpid) ?: connect(cpid) } catch (e: IOException) { warn("No se pudo conectar a $proc (pid $cpid): ${e.message}"); return }
        try {
            l.send(Commands.filters(filters.include, filters.exclude))
            if (trace) l.send(Commands.start())
            recorder.record(pkg, version, cpid, l.messages(), names = names, proc = proc) { }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("Se cortó la grabación de $proc (pid $cpid): ${e.message}")
        } finally {
            runCatching { l.close() }
        }
    }

    /** Estado/nota que ya tenía el controlador + contadores nuevos del grabador. */
    private fun mergeCaps(cur: Map<String, CaptureLive>?, s: Map<String, CaptureLive>): Map<String, CaptureLive> =
        (cur.orEmpty().keys + s.keys).associateWith { k ->
            val a = cur?.get(k); val b = s[k]
            CaptureLive(a?.state, b?.omitted ?: a?.omitted ?: 0, b?.trimmed ?: a?.trimmed ?: 0, b?.stored ?: a?.stored ?: 0, a?.note)
        }

    /** Repositorio de intervención de la sesión viva de [pkg] (null sin sesión grabando). */
    fun interventions(pkg: String): InterventionRepo? = synchronized(lock) { ivRepos[pkg] }

    /**
     * El usuario cambió el permiso de intervenir de [pkg] (el ajuste ya está guardado). Apagarlo con la sesión viva deshace todo;
     * encenderlo aplica desde el siguiente lanzamiento (el agente se arma con `allow intervene` al arrancar).
     */
    fun setInterveneAllowed(pkg: String, on: Boolean) {
        val repo = synchronized(lock) { ivAllow[pkg] = on; ivRepos[pkg] } ?: return
        scope.launch { runCatching { repo.gateChanged() } }
    }

    /** Consultas de memoria de la conexión actual de [pkg] (null sin conexión). */
    fun rpc(pkg: String): AgentRpc? = synchronized(lock) { rpcs[pkg] }

    /**
     * Manda ya al agente conectado el gancho de captura NUEVO [cfg] (que ya debe estar guardado en las configuraciones). false = no se pudo
     * mandar (sin conexión, agente sin v3 o sin el bit CAPTURE, o sin línea para el mapping): queda guardado y aplica al relanzar.
     */
    fun addCapture(pkg: String, cfg: CaptureConfig): Boolean = synchronized(lock) { capAdders[pkg] }?.invoke(cfg) ?: false

    /** Arma ya [w] en el agente conectado (ya debe estar guardada). null = sin conexión grabando: queda guardada y aplica al relanzar. */
    suspend fun stateWatchNow(pkg: String, w: StateWatch): StateLive? = synchronized(lock) { stateAdders[pkg] }?.invoke(w)

    /** Quita ya la vigilancia [key] del agente conectado; false = sin conexión o el agente no pudo quitarla. */
    suspend fun stateUnwatchNow(pkg: String, key: String): Boolean = synchronized(lock) { stateRemovers[pkg] }?.invoke(key) ?: false

    /** Enciende/apaga ya los contenedores estándar en el agente conectado (ya debe estar guardado). null = sin conexión grabando: aplica al relanzar. */
    suspend fun stateFrameworksNow(pkg: String, on: Boolean): String? = synchronized(lock) { stateFws[pkg] }?.invoke(on)

    fun setCapturing(pkg: String, on: Boolean) {
        val l = synchronized(lock) { links[pkg] } ?: return
        val gen = synchronized(lock) { gens[pkg] } ?: return
        scope.launch {
            runCatching { l.send(if (on) Commands.start() else Commands.stop()) }.onSuccess {
                // Reanudar a mano borra el aviso y vuelve a armar el freno.
                if (on) synchronized(lock) { brakes[pkg] }?.rearm()
                update(gen, pkg) { cur ->
                    (cur ?: LiveSession(pkg, 0, 0, 0, on)).copy(capturing = on, notice = if (on) null else cur?.notice)
                }
            }
        }
    }

    fun pushFilters(pkg: String) {
        val l = synchronized(lock) { links[pkg] } ?: return
        val gen = synchronized(lock) { gens[pkg] } ?: return
        scope.launch {
            val f = resolve(pkg).second
            val version = synchronized(lock) { versions[pkg] }
            val d = runCatching { version?.let { mapping(pkg, it) } }.getOrNull()
            val tr = FilterTranslator.toAgent(f, d)
            val t = tr.filters
            runCatching { l.send(Commands.filters(t.include, t.exclude)) }
            if (tr.collapsed) synchronized(lock) {
                if (gens[pkg] == gen) _live.update { m -> m[pkg]?.let { m + (pkg to it.copy(notice = "Filtros resumidos por tamaño")) } ?: m }
            }
        }
    }

    /** Estado por nombre de gancho: el peor de sus líneas (una sobrecarga que falla se ve). Sin respuesta útil = no disponible. */
    private fun captureStates(r: AgentMessage.HooksResult, names: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        names.forEachIndexed { i, n ->
            val st = if (r.status == 0) r.results.getOrNull(i)?.state ?: 2 else if (r.status == 1) 3 else 2
            out[n] = maxOf(out[n] ?: 0, st)
        }
        return out
    }

    private fun hooksSummary(
        r: AgentMessage.HooksResult, skipped: Int, label: String = "Pantallas",
        pendingOne: String = "se armará al cargar su clase", pendingMany: String = "se armarán al cargar su clase (si R8 la renombró, puede no llegar nunca)",
    ): String {
        if (r.status == 1) return "$label: el agente rechazó los ganchos (demasiadas líneas)"
        if (r.status != 0) return "$label: el agente no admite ganchos dinámicos"
        val by = r.results.groupingBy { it.state }.eachCount()
        val parts = listOf(
            0 to ("instalado" to "instalados"), 1 to (pendingOne to pendingMany),  // estado 1 del agente = la clase aún no se cargó
            2 to ("no disponible" to "no disponibles"), 3 to ("inválido" to "inválidos"),
        ).mapNotNull { (st, w) -> by[st]?.let { "$it ${if (it == 1) w.first else w.second}" } }.toMutableList()
        val base = "$label: " + parts.joinToString(", ").ifEmpty { "sin ganchos" }
        return if (skipped > 0) "$base · $skipped omitido${if (skipped == 1) "" else "s"}: sin equivalente en el mapping" else base
    }

    /** Cancela y espera (acotado) a que cada grabador cierre su sesión. */
    suspend fun shutdown(timeoutMs: Long) {
        val js = synchronized(lock) { jobs.values.toList() }
        js.forEach { it.cancel() }
        withTimeoutOrNull(timeoutMs) { js.joinAll() }
        withTimeoutOrNull(timeoutMs) { hwRelease { true } }
    }

    private companion object { const val IV_CAPS_MASK = 4 or 8 or 16
        const val NEEDS_RELAUNCH = "Relanza la app para capturar objetos"
        const val NO_REPLY = "Sin respuesta del agente"
        const val CAP_REPLY_TIMEOUT_MS = 10_000L
        const val FW_REFRESHES = 4
        const val CAPS_WAIT_MS = 5_000L }  // < STATE_WAIT_MS de QueryHandlers (12 s): la consulta recibe la respuesta

    /** Plazo de la respuesta de las capturas (los tests lo acortan). */
    @Volatile internal var capReplyTimeoutMs = CAP_REPLY_TIMEOUT_MS
}
