package com.lordmacu.inspector.ui.inspect

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo

/** Árbol de una app con la API de accesibilidad (UiAutomation suspendería el servicio y escondería la burbuja). */
class UiSnapshotter(private val service: AccessibilityService) {
    /** null si la app no tiene ninguna ventana en pantalla. Acotado por nodos, profundidad, largo de texto y tiempo. */
    fun take(pkg: String, maxNodes: Int = 5000, maxDepth: Int = 80, budgetMs: Long = 1000): UiSnapshot? {
        val deadline = SystemClock.uptimeMillis() + budgetMs
        // La caché de nodos del servicio solo se invalida con los eventos que recibe (no pide WINDOW_CONTENT_CHANGED): sin
        // vaciarla, un cambio dentro de la misma ventana (p. ej. una pestaña de Compose) sale con el árbol viejo.
        val fresh = Build.VERSION.SDK_INT >= 34 && runCatching { service.clearCache() }.getOrDefault(false)
        val roots = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        for (w in service.windows.orEmpty()) {
            val root = w.root ?: continue
            if (root.packageName?.toString() == pkg) roots += w.layer to root
        }
        if (roots.isEmpty()) service.rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg }?.let { roots += 0 to it }
        if (roots.isEmpty()) return null
        val nodes = ArrayList<UiNode>()
        var truncated = false
        val r = Rect()
        // Anchura (§8e.4): al cortar por nodos o por tiempo se pierde lo más profundo, no ramas enteras del final.
        data class Item(val n: AccessibilityNodeInfo, val parent: Int, val depth: Int, val window: Int)
        val queue = ArrayDeque<Item>()
        for ((layer, root) in roots.sortedBy { it.first }) queue.add(Item(root, -1, 0, layer))
        while (queue.isNotEmpty()) {
            val (n, parent, depth, window) = queue.removeFirst()
            if (nodes.size >= maxNodes || SystemClock.uptimeMillis() > deadline) { truncated = true; break }
            if (!fresh) n.refresh()  // API < 34: sin clearCache, se relee cada nodo (una IPC más por nodo)
            n.getBoundsInScreen(r)
            val id = nodes.size
            nodes += UiNode(
                id, parent, depth, n.className?.toString().orEmpty(), n.viewIdResourceName,
                n.text?.toString()?.take(MAX_TEXT), n.contentDescription?.toString()?.take(MAX_TEXT),
                r.left, r.top, r.right, r.bottom, n.isClickable, n.isEnabled, n.isVisibleToUser, window,
            )
            if (depth >= maxDepth) { if (n.childCount > 0) truncated = true; continue }
            // Cada getChild es una IPC: una lista enorme también corta por tiempo y por nodos dentro del bucle.
            for (k in 0 until n.childCount) {
                if (nodes.size + queue.size >= maxNodes || SystemClock.uptimeMillis() > deadline) { truncated = true; break }
                n.getChild(k)?.let { queue.add(Item(it, id, depth + 1, window)) }
            }
        }
        val (sw, sh) = screenSize()
        return UiSnapshot(pkg, SystemClock.uptimeMillis() * 1_000_000, nodes, truncated, sw, sh)
    }

    /** Tamaño real de la pantalla en píxeles (los mismos de getBoundsInScreen de los nodos); 0,0 si el sistema no lo da. */
    private fun screenSize(): Pair<Int, Int> = runCatching {
        val b = service.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        b.width() to b.height()
    }.getOrDefault(0 to 0)

    private companion object { const val MAX_TEXT = 200 }
}
