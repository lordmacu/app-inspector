package com.lordmacu.inspector.ui.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.IvState
import com.lordmacu.inspector.store.InterventionStore
import com.lordmacu.inspector.service.ForegroundApp
import com.lordmacu.inspector.service.InspectorConnection
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.store.InspectorSettings
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.SessionStores
import com.lordmacu.inspector.store.SnapshotInfo
import com.lordmacu.inspector.store.SnapshotStore
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.ui.inspect.OverlayHider
import com.lordmacu.inspector.ui.inspect.ScreenCapturer
import com.lordmacu.inspector.ui.inspect.ScreenshotTaker
import com.lordmacu.inspector.ui.inspect.UiNode
import com.lordmacu.inspector.ui.inspect.UiSnapshot
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import com.lordmacu.inspector.ui.inspect.UiTree
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.plus
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** La burbuja solo aparece sobre una app habilitada que no sea el propio Inspector. */
fun shouldShowBubble(foreground: String?, enabled: Set<String>, inspectorPkg: String): Boolean =
    foreground != null && foreground != inspectorPkg && foreground in enabled

/**
 * Burbuja overlay (TYPE_APPLICATION_OVERLAY) y su panel. La aloja [com.lordmacu.inspector.service.ForegroundWatcher];
 * todo se ejecuta en el hilo principal.
 */
class BubbleController(
    private val context: Context, private val snapshotter: UiSnapshotter? = null, capturer: ScreenCapturer? = null,
) : OverlayHider {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val settings = InspectorSettings.getInstance(context)
    // Una excepción de DataStore/SQLite en una corrutina de la burbuja se registra; nunca mata el proceso.
    private val scope = MainScope() + CoroutineExceptionHandler { _, e -> Log.e("Inspector", "burbuja", e) }
    private val owner = OverlayOwner()

    /** Paquete sobre el que está la burbuja; null = oculta. */
    val current = MutableStateFlow<String?>(null)
    val live: StateFlow<Map<String, LiveSession>> =
        InspectorConnection.live.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    @Volatile private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var savedX: Int? = null
    private var savedY: Int? = null
    private var panelHeight: Int? = null

    fun start() {
        owner.start()
        InspectorConnection.bind(context)
        scope.launch { live.collect { sweepMemStates(it) } }
        scope.launch {
            combine(ForegroundApp.pkg, settings.enabledApps) { fg, en ->
                fg.takeIf { shouldShowBubble(fg, en, context.packageName) }
            }.distinctUntilChanged().collect { pkg ->
                current.value = pkg
                if (pkg == null) hideAll() else showBubble()
            }
        }
    }

    fun stop() {
        hideAll()
        scope.cancel()
        owner.destroy()
    }

    // ---- acciones usadas por el contenido Compose ----

    fun storeFor(pkg: String): SessionStore = SessionStores.get(context, pkg)

    internal class SessionFeeds(val sessionId: Long, val net: NetFeed, val events: EventsFeed, val jobs: List<Job>)

    private val feeds = HashMap<String, SessionFeeds>()

    /**
     * Feeds de Red/Eventos de la sesión: viven con ella (sobreviven a cambios de pestaña y a cerrar el panel).
     * La base se abre en IO con tryGet; si la creó una versión más nueva, el Result trae el mensaje legible.
     * Debe llamarse desde el hilo principal (corrutina de composición).
     */
    private fun sessionEnded(pkg: String, sessionId: Long): Boolean {
        val s = live.value[pkg] ?: return false
        return s.sessionId != sessionId || s.state == SessionState.ENDED || s.state == SessionState.FAILED
    }

    internal suspend fun feedsResult(pkg: String, sessionId: Long): Result<SessionFeeds> {
        feeds[pkg]?.let { if (it.sessionId == sessionId) return Result.success(it) }
        val store = withContext(Dispatchers.IO) { SessionStores.tryGet(context, pkg) }
        return store.map { st ->
            feeds[pkg]?.let { old -> if (old.sessionId == sessionId) return@map old else old.jobs.forEach { j -> j.cancel() } }
            val src = StoreHookSource(st)
            // La marca "modificada" de Red sale de IV_EVENT 3 (guardado en iv_log por el repositorio de intervención).
            val net = NetFeed(src, sessionId, ivLog = { after -> runCatching { interventions(pkg)?.flush() }; runCatching { InterventionStore.log(st, sessionId, after, 200) }.getOrDefault(emptyList()) })
            val events = EventsFeed(src, sessionId)
            // Al terminar la sesión el feed hace un último sondeo y se detiene (la última foto sigue visible);
            // con el panel oculto sondea cada 1 s.
            val finished = { sessionEnded(pkg, sessionId) }
            val pollMs = { if (panel != null) 300L else 1000L }
            SessionFeeds(
                sessionId, net, events,
                listOf(scope.launch { net.run(finished, pollMs) }, scope.launch { events.run(finished, pollMs) }),
            ).also { feeds[pkg] = it }
        }
    }

    /**
     * Mapping de R8 de la versión con la que se grabó la sesión [sessionId] (como `ctl screen`); la instalada solo si la sesión
     * aún no tiene fila (arrancando). Lee y analiza el archivo: llamar en IO; null si no hay.
     */
    fun deobfuscatorFor(pkg: String, sessionId: Long): Deobfuscator? = runCatching {
        val svc = InspectorConnection.service.value ?: return null
        val version = svc.storeFor(pkg).sessions().firstOrNull { it.id == sessionId }?.versionName ?: versionOf(pkg)
        svc.mappingFor(pkg, version)
    }.getOrNull()

    // ---- Intervención (fase 7) ----

    /** Repositorio de intervención de la sesión viva de [pkg] (null sin sesión). */
    internal fun interventions(pkg: String): InterventionRepo? = InspectorConnection.service.value?.interventions(pkg)

    /** Estado de intervención de [pkg] (null sin sesión); cambia de repositorio con cada sesión nueva. */
    internal fun ivState(pkg: String): Flow<IvState?> =
        combine(InspectorConnection.service, live) { svc, m -> svc?.interventions(pkg) to m[pkg]?.sessionId }
            .distinctUntilChanged().flatMapLatest { (repo, _) -> repo?.state ?: flowOf(null) }

    /** Permiso de intervenir de [pkg] (ajuste guardado; apagado por defecto). */
    fun interveneAllowed(pkg: String): Flow<Boolean> = settings.intervene(pkg)

    /** Cambia el permiso: apagarlo con la sesión viva deshace todo. Aplica al agente en el siguiente lanzamiento. */
    fun setIntervene(pkg: String, on: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching { InspectorConnection.service.value?.setIntervene(pkg, on) ?: settings.setIntervene(pkg, on) }
        }
    }

    private val ivFeeds = HashMap<String, Pair<Long, com.lordmacu.inspector.ui.bubble.intervene.IvLogFeed>>()

    /** Registro de intervención de la sesión (acotado; hilo principal). */
    internal fun ivLogFeed(pkg: String, sessionId: Long): com.lordmacu.inspector.ui.bubble.intervene.IvLogFeed {
        ivFeeds[pkg]?.let { if (it.first == sessionId) return it.second }
        return com.lordmacu.inspector.ui.bubble.intervene.IvLogFeed(storeFor(pkg), sessionId) { interventions(pkg)?.flush() }.also { ivFeeds[pkg] = sessionId to it }
    }

    /** Filas que la lista Red ya tiene de la sesión (vacío si esa pestaña aún no se abrió). */
    internal fun netEntries(pkg: String, sessionId: Long): List<NetEntry> =
        feeds[pkg]?.takeIf { it.sessionId == sessionId }?.net?.entries?.value ?: emptyList()

    /** Abre el panel si no lo está (un hilo en pausa bloquea la app: el aviso no puede quedar escondido). */
    fun openPanelIfClosed() { if (panel == null) openPanel() }

    // ---- Memoria y capturas de objetos (todo bloqueante: llamar en IO) ----

    private fun sessionVersion(svc: com.lordmacu.inspector.service.InspectorService, pkg: String, sessionId: Long) =
        svc.storeFor(pkg).sessions().firstOrNull { it.id == sessionId }?.versionName ?: versionOf(pkg)

    /** Consultas de memoria de la conexión viva; null si no hay. */
    internal fun memoryEnv(pkg: String, sessionId: Long): MemEnv? {
        val svc = InspectorConnection.service.value ?: return null
        val repo = svc.memoryRepo(pkg, sessionId, sessionVersion(svc, pkg, sessionId)) ?: return null
        val rpc = svc.rpc(pkg) ?: return null
        val d = deobfuscatorFor(pkg, sessionId)
        return MemEnv(repo, com.lordmacu.inspector.memory.RepoMemorySource(repo, rpc), NameResolver.of(d), d)
    }

    private val memStates = HashMap<String, Pair<Long, MemoryUiState>>()

    /** Suelta el estado de Memoria de las sesiones que terminaron o ya no son la actual (cancela grabación y consultas). */
    private fun sweepMemStates(m: Map<String, LiveSession>) {
        val it = memStates.entries.iterator()
        while (it.hasNext()) {
            val (pkg, v) = it.next()
            val s = m[pkg]
            if (s == null || s.sessionId != v.first || s.state == SessionState.ENDED || s.state == SessionState.FAILED) { v.second.dispose(); it.remove() }
        }
    }

    /** Estado de la pestaña Memoria de la sesión (vive aquí, no en la composición: replegar el panel no cancela nada). Hilo principal. */
    internal fun memoryState(pkg: String, sessionId: Long): MemoryUiState {
        memStates[pkg]?.let { if (it.first == sessionId) return it.second else it.second.dispose() }
        return MemoryUiState(scope).also { memStates[pkg] = sessionId to it }
    }

    internal fun captureRepo(pkg: String, sessionId: Long): com.lordmacu.inspector.capture.CaptureRepo? {
        val svc = InspectorConnection.service.value ?: return null
        return svc.captureRepo(pkg, sessionId, sessionVersion(svc, pkg, sessionId))
    }

    fun captureConfigs(pkg: String) = InspectorConnection.service.value?.captureConfigs(pkg) ?: emptyList()

    /** Cuántas configuraciones quedaron fuera por el tope; null si el servicio no está. */
    fun saveCaptureConfigs(pkg: String, list: List<com.lordmacu.inspector.capture.CaptureConfig>): Int? =
        InspectorConnection.service.value?.saveCaptureConfigs(pkg, list)

    // ---- Instantánea con captura de pantalla ----

    /** null si el servicio no puede capturar. */
    val screenshots: ScreenshotTaker? = capturer?.let { ScreenshotTaker(it, this) }

    /** Overlays que no deben salir en la captura; INVISIBLE (no se quitan) para volver al mismo estado. */
    private fun overlayViews(): List<View> = listOfNotNull(bubble, panel, highlightView, pointer)

    private var hiddenFrom: Map<View, Int>? = null

    override suspend fun hide() = withContext(Dispatchers.Main) {
        val views = overlayViews()
        hiddenFrom = views.associateWith { it.visibility }
        views.forEach { it.visibility = View.INVISIBLE }
    }

    /** Devuelve a cada vista la visibilidad que tenía antes de [hide]. */
    override suspend fun restore() = withContext(Dispatchers.Main) {
        hiddenFrom?.forEach { (v, vis) -> v.visibility = vis }
        hiddenFrom = null
    }

    /** Toma y guarda una instantánea de [pkg] con su sesión; el texto del fallo (en español) va en el Result. */
    internal suspend fun takeSnapshot(pkg: String, live: LiveSession?): Result<SnapshotInfo> = runCatching {
        val store = withContext(Dispatchers.IO) { SessionStores.get(context, pkg) }
        // El árbol y el PNG se leen/guardan fuera del hilo principal; ocultar/restaurar se pasan al principal por su cuenta.
        withContext(Dispatchers.IO) { SnapshotStore.capture(store, pkg, live, snapshotter, screenshots) }
    }.onFailure { if (it !is IllegalStateException) Log.e(TAG, "instantánea", it) }

    // ---- Interfaz: señalar un elemento y resaltarlo ----

    /** Elemento señalado: [node] null si no se halló nada (entonces [message] dice por qué). */
    internal data class Picked(val pkg: String, val snapshot: UiSnapshot?, val node: UiNode?, val message: String?)

    internal val picked = MutableStateFlow<Picked?>(null)
    val pointing = MutableStateFlow(false)

    /** Pestaña con la que debe abrir el próximo panel (la lee y borra [PanelContent]). */
    @Volatile internal var pendingTab: BubbleTab? = null
    private var pointer: View? = null
    private var highlightView: HighlightView? = null

    private fun fullParams(flags: Int) = overlayParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    /** Cierra el panel y toma UN toque sobre la app; al soltarlo se lee la interfaz, se resalta el nodo y el panel vuelve. */
    fun startPointing() {
        if (pointer != null || current.value == null || !Settings.canDrawOverlays(context)) return
        closePanel()
        val layer = PointerLayer(
            context, onPick = ::onPointed,
            onCancel = { stopPointing(); pendingTab = BubbleTab.INTERFAZ; openPanel() },
        )
        runCatching { wm.addView(layer, fullParams(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)) }
            .onSuccess { pointer = layer; pointing.value = true }
            .onFailure { Log.e(TAG, "no se pudo mostrar la capa de selección", it); openPanel() }
    }

    private fun stopPointing() {
        pointer?.let { v -> runCatching { wm.removeView(v) } }
        pointer = null
        pointing.value = false
    }

    private fun onPointed(x: Int, y: Int) {
        val pkg = current.value
        stopPointing()
        if (pkg == null) return
        scope.launch {
            val snap = withContext(Dispatchers.IO) { runCatching { snapshotter?.take(pkg) }.getOrNull() }
            val node = snap?.let { UiTree.hitTest(it, x, y) }
            picked.value = Picked(
                pkg, snap, node,
                when {
                    snapshotter == null -> "El servicio de accesibilidad no está listo."
                    snap == null -> "No se pudo leer la interfaz de la app (¿sigue en pantalla?)."
                    node == null -> "No hay ningún elemento en ese punto."
                    else -> null
                },
            )
            node?.let { highlight(it) }
            pendingTab = BubbleTab.INTERFAZ
            openPanel()
        }
    }

    /** Elige otro nodo del mismo árbol (ancestro o hijo) y lo resalta. */
    internal fun select(node: UiNode) {
        picked.value = picked.value?.copy(node = node, message = null)
        highlight(node)
    }

    fun highlight(node: UiNode) {
        val v = highlightView ?: HighlightView(context).also { hv ->
            runCatching {
                wm.addView(
                    hv, fullParams(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
                )
            }.onSuccess { highlightView = hv }.onFailure { Log.e(TAG, "no se pudo resaltar", it) }
        }
        v.bounds = Rect(node.l, node.t, node.r, node.b)
    }

    fun clearHighlight() {
        highlightView?.let { v -> runCatching { wm.removeView(v) } }
        highlightView = null
    }

    fun versionOf(pkg: String): String =
        runCatching { context.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"

    fun relaunch(pkg: String, fromStart: Boolean) {
        scope.launch { InspectorConnection.launch(context, pkg, fromStart) }
    }

    fun reconnect(pkg: String) {
        InspectorConnection.service.value?.reconnect(pkg)
    }

    fun setCapturing(pkg: String, on: Boolean) {
        InspectorConnection.service.value?.setCapturing(pkg, on)
    }

    fun mute(pkg: String, prefix: String) {
        scope.launch {
            withContext(Dispatchers.IO) { settings.mute(pkg, versionOf(pkg), prefix) }
            InspectorConnection.service.value?.pushFilters(pkg)
            Toast.makeText(context, "Silenciado: ${prefix.removeSuffix(".").removeSuffix(";")}", Toast.LENGTH_SHORT).show()
        }
    }

    fun filters(pkg: String): Flow<FilterSet> = settings.filters(pkg)

    fun muted(pkg: String): Flow<Set<String>> = settings.muted(pkg, versionOf(pkg))

    fun saveFilters(pkg: String, f: FilterSet) {
        scope.launch {
            withContext(Dispatchers.IO) { settings.setFilters(pkg, f) }
            InspectorConnection.service.value?.pushFilters(pkg)
            Toast.makeText(context, "Filtros aplicados", Toast.LENGTH_SHORT).show()
        }
    }

    fun togglePanel() {
        if (panel != null) closePanel() else openPanel()
    }

    fun closePanel() {
        clearHighlight()
        panel?.let { v -> runCatching { wm.removeView(v) } }
        panel = null
    }

    // ---- ventanas ----

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    private fun overlayParams(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT,
    )

    private fun showBubble() {
        if (bubble != null) return
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "sin permiso de superposición: no se muestra la burbuja")
            return
        }
        val bounds = wm.currentWindowMetrics.bounds
        val p = overlayParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX ?: (bounds.width() - dp(BUBBLE_DP))
            y = savedY ?: (bounds.height() / 3)
        }
        var sx = 0
        var sy = 0
        lateinit var frame: DragFrame
        frame = DragFrame(
            context,
            onStart = { sx = p.x; sy = p.y },
            onMove = { dx, dy ->
                p.x = sx + dx.toInt(); p.y = sy + dy.toInt()
                runCatching { wm.updateViewLayout(frame, p) }
            },
            onRelease = { snapToEdge(frame, p) },
        )
        frame.addView(ComposeView(context).apply { setContent { BubbleDot(this@BubbleController) } })
        owner.attach(frame)
        runCatching { wm.addView(frame, p) }
            .onSuccess { bubble = frame; bubbleParams = p }
            .onFailure { Log.e(TAG, "no se pudo mostrar la burbuja", it) }
    }

    private fun snapToEdge(v: View, p: WindowManager.LayoutParams) {
        val b = wm.currentWindowMetrics.bounds
        p.x = if (p.x + v.width / 2 < b.width() / 2) 0 else b.width() - v.width
        p.y = p.y.coerceIn(0, (b.height() - v.height).coerceAtLeast(0))
        savedX = p.x
        savedY = p.y
        runCatching { wm.updateViewLayout(v, p) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openPanel() {
        // ya abierto (p. ej. onPointed vuelve tras un snapshot lento y el usuario ya lo abrió): un segundo addView quedaría huérfano
        if (panel != null || current.value == null || !Settings.canDrawOverlays(context)) return
        val b = wm.currentWindowMetrics.bounds
        val p = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT, panelHeight ?: (b.height() * 0.55).toInt(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        val root = PanelFrame(context, onBack = ::closePanel)
        var sh = 0
        val handle = FrameLayout(context).apply {
            setBackgroundColor(PANEL_BG)
            addView(
                View(context).apply {
                    background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(Color.GRAY) }
                },
                FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER),
            )
            // Deslizar el asa cambia la altura del panel (coordenadas crudas: la vista se mueve con el dedo).
            var downY = 0f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downY = e.rawY; sh = p.height }
                    MotionEvent.ACTION_MOVE -> {
                        p.height = (sh - (e.rawY - downY).toInt()).coerceIn((b.height() * 0.2).toInt(), (b.height() * 0.92).toInt())
                        panelHeight = p.height
                        runCatching { wm.updateViewLayout(root, p) }
                    }
                }
                true
            }
        }
        root.addView(handle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22)))
        root.addView(
            ComposeView(context).apply { setContent { PanelContent(this@BubbleController) } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        owner.attach(root)
        runCatching { wm.addView(root, p) }
            .onSuccess { panel = root; panelParams = p }
            .onFailure { Log.e(TAG, "no se pudo abrir el panel", it); return }
        // La burbuja queda por encima del panel.
        val bv = bubble
        val bp = bubbleParams
        if (bv != null && bp != null) runCatching { wm.removeView(bv); wm.addView(bv, bp) }
    }

    private fun hideAll() {
        stopPointing()
        picked.value = null
        closePanel()
        bubble?.let { v -> runCatching { wm.removeView(v) } }
        bubble = null
    }

    companion object {
        private const val TAG = "InspectorBubble"
        const val BUBBLE_DP = 56
        private const val PANEL_BG = 0xFF141218.toInt()
    }
}

/** Dueño de ciclo de vida/estado/ViewModels para los ComposeView del overlay (no hay Activity). */
private class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
    override val viewModelStore = ViewModelStore()

    fun start() {
        saved.performAttach()
        saved.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }

    fun attach(v: View) {
        v.setViewTreeLifecycleOwner(this)
        v.setViewTreeSavedStateRegistryOwner(this)
        v.setViewTreeViewModelStoreOwner(this)
    }
}

/** Arrastre con coordenadas crudas; un toque sin arrastre llega intacto al ComposeView hijo. */
private class DragFrame(
    context: Context,
    private val onStart: () -> Unit,
    private val onMove: (Float, Float) -> Unit,
    private val onRelease: () -> Unit,
) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; dragging = false }
            MotionEvent.ACTION_MOVE -> if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                dragging = true
                onStart()
            }
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                    dragging = true
                    onStart()
                }
                if (dragging) onMove(e.rawX - downX, e.rawY - downY)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) onRelease()
                dragging = false
            }
        }
        return true
    }
}

/** Raíz del panel: la tecla atrás lo cierra. */
private class PanelFrame(context: Context, private val onBack: () -> Unit) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) onBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
