package com.lordmacu.inspector.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import com.lordmacu.inspector.MainActivity
import com.lordmacu.inspector.ui.bubble.BubbleController

/**
 * Detecta la app en primer plano con TYPE_WINDOW_STATE_CHANGED y aloja la burbuja (vive mientras
 * el servicio de accesibilidad esté activo).
 */
class ForegroundWatcher : AccessibilityService() {
    private var bubble: BubbleController? = null
    private var ignored: Set<String> = emptySet()

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Teclados y la barra del sistema no cambian la app "de fondo": no deben esconder la burbuja.
        val imes = runCatching {
            getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName }
        }.getOrDefault(emptyList())
        ignored = (imes + listOf("com.android.systemui")).toSet()
        bubble = BubbleController(this).also { it.start() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg in ignored) return
        // Ventanas propias que no son la Activity (burbuja/panel overlay): no cambian el primer plano.
        if (pkg == packageName && event.className?.toString() != MainActivity::class.java.name) return
        ForegroundApp.update(pkg)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        bubble?.stop()
        bubble = null
        ForegroundApp.update(null)
        super.onDestroy()
    }
}
