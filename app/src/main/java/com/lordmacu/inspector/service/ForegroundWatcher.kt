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
import com.lordmacu.inspector.ui.inspect.UiMarkWriter
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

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
        bubble = BubbleController(this).also { it.start() }
        InspectorConnection.bind(this)
        marks = UiMarkWriter(scope, { SessionStores.get(applicationContext, it) }, { InspectorConnection.service.value?.live?.value.orEmpty() })
        val snapshotter = UiSnapshotter(this)
        query = QueryServer(QueryHandlers(applicationContext) { snapshotter }, android.os.Process.myUid()).also { it.start() }
    }

    /** Marca de ventana o toque de una app con sesión viva (ts en ns de uptimeMillis, el reloj del agente). */
    private fun mark(event: AccessibilityEvent, kind: Int) {
        val w = marks ?: return
        val pkg = event.packageName?.toString() ?: return
        val live = InspectorConnection.service.value?.live?.value?.get(pkg) ?: return
        val src = if (kind == 0) null else event.source
        val b = android.graphics.Rect().also { src?.getBoundsInScreen(it) }
        val m = UiMark(
            event.eventTime * 1_000_000, kind, (src?.className ?: event.className)?.toString().orEmpty(),
            src?.viewIdResourceName.orEmpty(), (src?.text ?: src?.contentDescription ?: event.text.firstOrNull())?.toString()?.take(200).orEmpty(),
            if (src == null) "" else "${b.left},${b.top},${b.right},${b.bottom}", live.eventCount,
        )
        w.offer(pkg, m)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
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
        ForegroundApp.update(null)
        super.onDestroy()
    }
}
