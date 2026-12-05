package com.lordmacu.inspector.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import com.lordmacu.inspector.MainActivity
import com.lordmacu.inspector.query.QueryHandlers
import com.lordmacu.inspector.query.QueryServer
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.store.SessionStores
import com.lordmacu.inspector.ui.bubble.BubbleController
import com.lordmacu.inspector.ui.inspect.AccessibilityCapturer
import com.lordmacu.inspector.ui.inspect.UiAction
import com.lordmacu.inspector.ui.inspect.UiMarkWriter
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.widget.Toast

/**
 * Detecta la app en primer plano con TYPE_WINDOW_STATE_CHANGED y aloja la burbuja (vive mientras
 * el servicio de accesibilidad esté activo).
 */
class ForegroundWatcher : AccessibilityService() {
    private var bubble: BubbleController? = null
    private var ignored: Set<String> = emptySet()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var marks: UiMarkWriter? = null
    private var query: QueryServer? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Teclados y la barra del sistema no cambian la app "de fondo": no deben esconder la burbuja.
        val imes = runCatching {
            getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName }
        }.getOrDefault(emptyList())
        ignored = (imes + listOf("com.android.systemui")).toSet()
        val snapshotter = UiSnapshotter(this)
        bubble = BubbleController(this, snapshotter, AccessibilityCapturer(this)).also { it.start() }
        InspectorConnection.bind(this)
        val writer = UiMarkWriter(scope, { SessionStores.get(applicationContext, it) }, { InspectorConnection.service.value?.live?.value.orEmpty() })
        marks = writer
        val uiAction = UiAction(this, snapshotter)
        val server = QueryServer(QueryHandlers(applicationContext, { writer.dropped.value }, { bubble?.screenshots }, { uiAction }) { snapshotter }, android.os.Process.myUid())
        query = server
        current = this
        server.start {
            // El nombre lo sigue ocupando otro proceso tras ~5 s de reintentos: sin esto el fallo solo estaría en el log.
            android.os.Handler(mainLooper).post {
                Toast.makeText(this, "El Inspector no pudo abrir @inspector.app (otro proceso lo ocupa): las consultas desde la PC no funcionarán", Toast.LENGTH_LONG).show()
            }
        }
        // Tras un reenganche la app de primer plano no cambió (no llega WINDOW_STATE_CHANGED): se siembra para que vuelva la burbuja.
        runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            ?.takeIf { it !in ignored && it != packageName }?.let(ForegroundApp::update)
    }

    /**
     * Marca de ventana o toque de una app con sesión grabando (ts en ns de uptimeMillis, el reloj del agente). ts y traceSeq se
     * toman aquí; `event.source` (IPC síncrona a la app, puede tardar) se pide en el hilo IO sobre una copia del evento.
     * Correlación con `ui.click` (Task 8): TYPE_VIEW_CLICKED sale al final de performClick, así que la marca llega DESPUÉS del
     * gancho: hay que buscar el último `ui.click` con ts <= ts de la marca, no igualdad exacta.
     */
    private fun mark(event: AccessibilityEvent, kind: Int) {
        val w = marks ?: return
        val pkg = event.packageName?.toString() ?: return
        val live = InspectorConnection.service.value?.live?.value?.get(pkg)?.takeIf { UiMarkWriter.recordable(it) } ?: return
        val ts = event.eventTime * 1_000_000
        if (kind == 0) { w.offer(pkg, UiMark(ts, 0, event.className?.toString().orEmpty(), traceSeq = live.eventCount)); return }
        val copy = AccessibilityEvent(event)
        scope.launch {
            val src = runCatching { copy.source }.getOrNull()
            if (android.util.Log.isLoggable("InspectorTapDbg", android.util.Log.DEBUG)) android.util.Log.d("InspectorTapDbg", "copia en IO: source=${if (src == null) "null" else "ok"}")
            val b = android.graphics.Rect().also { src?.getBoundsInScreen(it) }
            w.offer(pkg, UiMark(
                ts, kind, (src?.className ?: copy.className)?.toString().orEmpty(), src?.viewIdResourceName.orEmpty(),
                (src?.text ?: src?.contentDescription ?: copy.text.firstOrNull())?.toString()?.take(200).orEmpty(),
                if (src == null) "" else "${b.left},${b.top},${b.right},${b.bottom}", live.eventCount,
            ))
        }
    }

    /** Diagnóstico (`setprop log.tag.InspectorTapDbg DEBUG`): ¿llega `event.source` en el hilo principal, y bounds/id? */
    private fun tapDiag(event: AccessibilityEvent) {
        val t0 = android.os.SystemClock.uptimeMillis()
        val src = runCatching { event.source }.getOrNull()
        val r = android.graphics.Rect().also { src?.getBoundsInScreen(it) }
        android.util.Log.d(
            "InspectorTapDbg",
            "principal: source=${if (src == null) "null" else "ok"} id=${src?.viewIdResourceName} bounds=$r " +
                "cls=${event.className} retraso=${t0 - event.eventTime} ms, IPC=${android.os.SystemClock.uptimeMillis() - t0} ms",
        )
        val copy = AccessibilityEvent(event)
        scope.launch {
            val late = runCatching { copy.source }.getOrNull()
            android.util.Log.d("InspectorTapDbg", "copia en IO (sin sesión): source=${if (late == null) "null" else "ok"} id=${late?.viewIdResourceName}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && android.util.Log.isLoggable("InspectorTapDbg", android.util.Log.DEBUG)) tapDiag(event)
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> { mark(event, 1); return }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> { mark(event, 2); return }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> mark(event, 0)
            else -> return
        }
        val pkg = event.packageName?.toString() ?: return
        if (pkg in ignored) return
        // Ventanas propias que no son la Activity (burbuja/panel overlay): no cambian el primer plano.
        if (pkg == packageName && event.className?.toString() != MainActivity::class.java.name) return
        ForegroundApp.update(pkg)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        query?.stop(); query = null
        scope.cancel()
        bubble?.stop()
        bubble = null
        // Una instancia vieja que muere después de conectarse la nueva no le borra el estado.
        if (current === this) { current = null; ForegroundApp.update(null) }
        super.onDestroy()
    }

    private companion object { @Volatile var current: ForegroundWatcher? = null }
}
