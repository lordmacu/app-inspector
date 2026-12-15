package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.SessionStoreTooNewException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.util.Log
import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.daemon.DaemonClient
import com.lordmacu.inspector.mapping.MappingStore
import com.lordmacu.inspector.store.Exporter
import com.lordmacu.inspector.store.InspectorSettings
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.SessionStores
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.store.MemoryStore
import com.lordmacu.inspector.capture.CaptureConfigStore
import com.lordmacu.inspector.capture.CaptureRepo
import com.lordmacu.inspector.ui.NameResolver
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

class InspectorService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@InspectorService }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Inspector", "coroutine", e) },
    )
    private val daemon = DaemonClient()
    private val mappings by lazy { MappingStore(File(filesDir, "mappings")) }

    /**
     * Arranque del servicio, antes de grabar nada: enabled-apps.txt al día con DataStore (M7) y cierre de las
     * sesiones que dejó abiertas un proceso anterior (M9; aquí todavía no hay ninguna viva). Cada lanzamiento lo espera.
     */
    private val startup: Deferred<Unit> by lazy {
        scope.async {
            runCatching { InspectorSettings.getInstance(applicationContext).syncEnabledFile() }
                .onFailure { Log.e("Inspector", "sync enabled-apps", it) }
            val now = System.currentTimeMillis()
            for (pkg in SessionStores.knownPackages(applicationContext)) {
                runCatching {
                    // Una base más nueva que este Inspector se salta (un aviso en el log); no se toca ni se cierra nada.
                    val store = SessionStores.tryGet(applicationContext, pkg).getOrElse {
                        if (it is SessionStoreTooNewException) { Log.w("Inspector", "$pkg: ${it.message}"); return@runCatching }
                        throw it
                    }
                    val orphan = store.sessions().firstOrNull { it.endedAt == null }  // la más reciente abierta
                    val open = store.sessions().filter { it.endedAt == null }.map { it.id }
                    store.closeOrphans(now)
                    open.forEach { exportClosed(pkg, it) }
                    // Si la app de esa sesión sigue viva con su agente, se ofrece reconectar sin relanzarla.
                    if (orphan != null && orphan.pid > 0 && probe(pkg, orphan.pid)) {
                        controller.adoptOrphan(pkg, orphan.pid, "el Inspector se reinició; la app sigue viva")
                    }
                }.onFailure { Log.e("Inspector", "huérfanas $pkg", it) }
            }
        }
    }

    private val controller by lazy {
        SessionController(
            scope = scope,
            recorder = SessionRecorder(::storeFor, onClosed = ::exportClosed) { System.currentTimeMillis() },
            resolve = { pkg ->
                startup.await()
                val v = versionOf(pkg)
                v to InspectorSettings.getInstance(applicationContext).effective(pkg, v).first()
            },
            daemonLaunch = { pkg, trace, include, exc, cfg, nativeTls, traceMain, memCap, late, procs, webviewDbg -> daemon.launchReply(pkg, trace, include, exc, cfg, procs = procs, nativeTls = nativeTls, traceMain = traceMain, webviewDbg = webviewDbg, memCap = memCap, late = late) },
            childAgents = { pkg -> daemon.agents(pkg).map { DaemonClient.parseAgents(it) }.getOrDefault(emptyList()) },
            excMode = { pkg -> InspectorSettings.getInstance(applicationContext).excMode(pkg).first() },
            allowCall = { pkg -> InspectorSettings.getInstance(applicationContext).allowCall(pkg).first() },
            connect = { throw java.io.IOException("sin verificación de uid: se usa connectApp") },  // connectApp siempre está presente; sin uid esperado un impostor se haría pasar por el agente
            connectApp = { pkg, pid ->
                val uid = try { packageManager.getApplicationInfo(pkg, 0).uid }
                catch (e: android.content.pm.PackageManager.NameNotFoundException) { throw java.io.IOException("$pkg no está instalada") }
                SocketLink(AgentClient(pid, uid, pkg).also { it.connect() })
            },
            probe = ::probe,
            mapping = { pkg, v -> mappings.get(pkg, v) },
            captureConfigs = ::captureConfigs,
            nativeHookConfigs = ::nativeHookConfigs,
            bpConfigs = ::bpConfigs,
            allowIntervene = { pkg -> InspectorSettings.getInstance(applicationContext).intervene(pkg).first() },
            storeFor = ::storeFor,
            stateConfig = ::stateConfig,
            perfOn = { com.lordmacu.inspector.daemon.DaemonClient().perf(true) },
            perfOff = { com.lordmacu.inspector.daemon.DaemonClient.perfOffUnlessPinned() },
            pinPerf = { com.lordmacu.inspector.daemon.DaemonClient.pinPerf() },
        )
    }
    val live: StateFlow<Map<String, LiveSession>> get() = controller.live

    private val exporter by lazy { Exporter(applicationContext) }

    /** Exporta la sesión recién cerrada si el ajuste está activo; en `scope` (no bloquea al grabador) y sin tumbar nada si falla. */
    private fun exportClosed(pkg: String, sessionId: Long) {
        scope.launch {
            runCatching {
                if (InspectorSettings.getInstance(applicationContext).exportOnClose.first()) exporter.exportToDocuments(pkg, sessionId)
            }.onFailure { Log.w("Inspector", "exportar $pkg/$sessionId", it) }
        }
    }

    // El servicio es el único que graba (único que llama a appendBatch): enciende aquí el indexado de análisis de la
    // sesión viva. Otros procesos (burbuja, pantalla Apps) abren la misma base solo para leer y no deben indexar de fondo.
    fun storeFor(pkg: String): SessionStore = SessionStores.get(applicationContext, pkg).also { it.indexAnalysis = true }

    private val captureDir by lazy { File(filesDir, "capture") }

    /** Configuraciones de captura de objetos de [pkg] (nombres reales, como mucho 32). */
    fun captureConfigs(pkg: String): List<CaptureConfig> = CaptureConfigStore.load(captureDir, pkg)

    /** Guarda las configuraciones; devuelve cuántas quedaron fuera por el tope de 32 (la UI debe decirlo). Aplican al siguiente lanzamiento o reconexión. */
    fun saveCaptureConfigs(pkg: String, list: List<CaptureConfig>): Int = CaptureConfigStore.save(captureDir, pkg, list)

    private val nhookDir by lazy { File(filesDir, "nhook") }

    /** Ganchos nativos pre-armados de [pkg] (máx. 8); se aplican al siguiente lanzamiento. */
    fun nativeHookConfigs(pkg: String) = com.lordmacu.inspector.memory.NativeHookConfigStore.load(nhookDir, pkg)
    fun saveNativeHookConfigs(pkg: String, list: List<com.lordmacu.inspector.memory.NativeHookConfig>) =
        com.lordmacu.inspector.memory.NativeHookConfigStore.save(nhookDir, pkg, list)

    private val bpDir by lazy { File(filesDir, "bp") }

    /** Puntos de parada pre-armados de [pkg] (máx. 64); se aplican al siguiente lanzamiento. */
    fun bpConfigs(pkg: String) = com.lordmacu.inspector.intervene.BpConfigStore.load(bpDir, pkg)
    fun saveBpConfigs(pkg: String, list: List<com.lordmacu.inspector.intervene.BpConfig>) =
        com.lordmacu.inspector.intervene.BpConfigStore.save(bpDir, pkg, list)

    private val stateDir by lazy { File(filesDir, "state") }

    /** Vigilancias de estado de [pkg] (nombres reales, como mucho 32). */
    fun stateConfig(pkg: String): com.lordmacu.inspector.state.StateConfig = com.lordmacu.inspector.state.StateConfigStore.load(stateDir, pkg)

    /** Guarda las vigilancias; devuelve cuántas quedaron fuera por el tope de 32. Aplican al siguiente lanzamiento o reconexión (o ya, con [stateWatchNow]). */
    fun saveStateConfig(pkg: String, c: com.lordmacu.inspector.state.StateConfig): Int = com.lordmacu.inspector.state.StateConfigStore.save(stateDir, pkg, c)

    /** Capturas guardadas de una sesión con nombres reales (bloqueante: usar fuera del hilo principal). */
    fun captureRepo(pkg: String, sessionId: Long, version: String): CaptureRepo {
        val d = runCatching { mappings.get(pkg, version) }.getOrNull()
        return CaptureRepo(storeFor(pkg), sessionId, NameResolver.of(d), d)
    }

    /** Consultas de memoria de la conexión viva de [pkg] con nombres reales y lo visto guardado en la sesión; null sin conexión. Bloqueante (mapping): usar en IO. */
    fun memoryRepo(pkg: String, sessionId: Long, version: String): MemoryRepo? {
        val rpc = controller.rpc(pkg) ?: return null
        val d = runCatching { mappings.get(pkg, version) }.getOrNull()
        return MemoryRepo(rpc, MemoryStore(storeFor(pkg)), sessionId, NameResolver.of(d), d, System::currentTimeMillis)
    }

    // Para las consultas de la PC (QueryHandlers).
    fun mappingFor(pkg: String, version: String) = mappings.get(pkg, version)
    fun mappingInfo(pkg: String) = mappings.info(pkg)
    /** Consultas de memoria de la conexión actual de [pkg] (null sin conexión). */
    fun rpc(pkg: String) = controller.rpc(pkg)
    /** Intervención de la sesión viva de [pkg] (null sin sesión). */
    fun interventions(pkg: String) = controller.interventions(pkg)
    /** Guarda el permiso de intervenir de [pkg] y avisa a la sesión viva (apagarlo deshace todo). */
    suspend fun setIntervene(pkg: String, on: Boolean) {
        InspectorSettings.getInstance(applicationContext).setIntervene(pkg, on)
        controller.setInterveneAllowed(pkg, on)
    }
    /** Manda ya un gancho de captura nuevo (ver [SessionController.addCapture]). */
    fun addCapture(pkg: String, cfg: CaptureConfig) = controller.addCapture(pkg, cfg)
    /** Arma/quita ya una vigilancia en la sesión viva (ver [SessionController.stateWatchNow]). */
    suspend fun stateWatchNow(pkg: String, w: com.lordmacu.inspector.state.StateWatch) = controller.stateWatchNow(pkg, w)
    suspend fun stateUnwatchNow(pkg: String, key: String) = controller.stateUnwatchNow(pkg, key)
    suspend fun stateFrameworksNow(pkg: String, on: Boolean) = controller.stateFrameworksNow(pkg, on)
    fun saveMapping(pkg: String, version: String, input: java.io.InputStream, max: Long) = mappings.save(pkg, version, input, max)

    /** Un solo intento: si el socket abstracto existe, la app sigue viva (el agente lo cierra al morir). */
    private fun probe(pkg: String, pid: Int): Boolean = runCatching {
        val uid = packageManager.getApplicationInfo(pkg, 0).uid
        AgentClient(pid, uid, pkg).also { it.connect(timeoutMs = 0) }.close()
    }.isSuccess

    override fun onCreate() {
        super.onCreate()
        startup.start()
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Tiempo acotado para que cada grabador cierre su sesión (ended_at) antes de matar el scope.
        runCatching { runBlocking { controller.shutdown(2_000) } }
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "App Inspector", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("App Inspector").setContentText("Inspeccionando apps")
            .setSmallIcon(android.R.drawable.ic_menu_info_details).setOngoing(true).build()
    }

    private fun versionOf(pkg: String): String =
        runCatching { packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"

    fun launch(pkg: String, traceFromStart: Boolean, traceMain: Boolean = false, nativeTls: Boolean = false, memCap: String = "", late: Boolean = false, procs: List<String> = emptyList(), webviewDbg: Boolean = false) = controller.launch(pkg, traceFromStart, traceMain, nativeTls, memCap, late, procs, webviewDbg)
    fun setCapturing(pkg: String, on: Boolean) = controller.setCapturing(pkg, on)
    fun pushFilters(pkg: String) = controller.pushFilters(pkg)
    fun reconnect(pkg: String, pid: Int? = null) = controller.reconnect(pkg, pid)

    companion object {
        private const val CHANNEL = "inspector"
        private const val NOTIF_ID = 1
    }
}
