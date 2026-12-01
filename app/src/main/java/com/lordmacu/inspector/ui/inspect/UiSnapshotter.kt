package com.lordmacu.inspector.ui.inspect

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** Árbol de una app con la API de accesibilidad (UiAutomation suspendería el servicio y escondería la burbuja). */
class UiSnapshotter(private val service: AccessibilityService) {
    /** null si la app no tiene ninguna ventana en pantalla. Acotado por nodos, profundidad, largo de texto y tiempo. */
    fun take(pkg: String, maxNodes: Int = 5000, maxDepth: Int = 80, budgetMs: Long = 1000): UiSnapshot? {
        val deadline = SystemClock.uptimeMillis() + budgetMs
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
        fun walk(n: AccessibilityNodeInfo, parent: Int, depth: Int, window: Int) {
            if (nodes.size >= maxNodes || depth > maxDepth || SystemClock.uptimeMillis() > deadline) { truncated = true; return }
            n.getBoundsInScreen(r)
            val id = nodes.size
            nodes += UiNode(
                id, parent, depth, n.className?.toString().orEmpty(), n.viewIdResourceName,
                n.text?.toString()?.take(MAX_TEXT), n.contentDescription?.toString()?.take(MAX_TEXT),
                r.left, r.top, r.right, r.bottom, n.isClickable, n.isEnabled, n.isVisibleToUser, window,
            )
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, id, depth + 1, window)
                if (truncated) break
            }
        }
        for ((layer, root) in roots.sortedBy { it.first }) {
            walk(root, -1, 0, layer)
            if (truncated) break
        }
        return UiSnapshot(pkg, SystemClock.uptimeMillis() * 1_000_000, nodes, truncated)
    }

    private companion object { const val MAX_TEXT = 200 }
}
