package com.lordmacu.inspector.ui.inspect

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.lordmacu.inspector.util.Json
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Falla con mensaje para el usuario (lo manda el servidor como `err …`). */
class UiActionException(message: String) : RuntimeException(message)

/**
 * Toques e inyección de texto por el servicio de accesibilidad (dispatchGesture / performAction), sobre la app en pantalla.
 * Resuelve el nodo por viewId o por id del árbol de [snapshotter] y toca el centro de su bounds. El permiso lo revisa el handler.
 */
class UiAction(private val service: AccessibilityService, private val snapshotter: UiSnapshotter) {
    /** Acciones globales por nombre (no necesitan foco). */
    private val globals = mapOf(
        "back" to AccessibilityService.GLOBAL_ACTION_BACK,
        "home" to AccessibilityService.GLOBAL_ACTION_HOME,
        "recents" to AccessibilityService.GLOBAL_ACTION_RECENTS,
        "notifications" to AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
    )

    /** Toca el centro del bounds del nodo (por viewId o id del árbol); con [longPress], mantiene el toque ~600 ms. Devuelve el nodo tocado. */
    fun tap(pkg: String, viewId: String?, id: Int?, longPress: Boolean = false): ByteArray {
        requireFront(pkg)
        val snap = snapshotter.take(pkg) ?: throw UiActionException("la app $pkg no está al frente")
        val node = UiTree.resolve(snap, viewId, id)
            ?: throw UiActionException("no encuentro un nodo " + (if (id != null) "con id $id" else "con viewId $viewId") + " en pantalla")
        UiTree.tapProblem(node, snap.screenW, snap.screenH)?.let { throw UiActionException(it) }
        val (x, cy) = UiTree.tapPoint(node, snap.screenW, snap.screenH)
        val y = safeTapY(node.t.coerceAtLeast(0), if (snap.screenH > 0) node.b.coerceAtMost(snap.screenH) else node.b, cy, snap.screenH)  // edge-to-edge: el centro de un nodo del borde cae bajo la barra de estado/navegación
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, if (longPress) LONGPRESS_MS else TAP_MS)).build()
        if (!dispatch(gesture, if (longPress) LONGPRESS_MS else TAP_MS)) throw UiActionException("el sistema no aceptó el gesto (¿el servicio no puede tocar?)")
        return ("{\"tapped\":{\"id\":${node.id},\"viewId\":${Json.quote(node.viewId)},\"cls\":${Json.quote(node.cls)}," +
            "\"text\":${Json.quote(node.text)},\"x\":$x,\"y\":$y,\"longPress\":$longPress}}").toByteArray()
    }

    /** Desliza desde el centro del nodo en [dir] (up/down/left/right = dirección del dedo), recorriendo [frac] del nodo, en [durMs]. */
    fun swipe(pkg: String, viewId: String?, id: Int?, dir: String, frac: Double, durMs: Long): ByteArray {
        requireFront(pkg)
        val snap = snapshotter.take(pkg) ?: throw UiActionException("la app $pkg no está al frente")
        val node = UiTree.resolve(snap, viewId, id)
            ?: throw UiActionException("no encuentro un nodo " + (if (id != null) "con id $id" else "con viewId $viewId") + " en pantalla")
        UiTree.tapProblem(node, snap.screenW, snap.screenH)?.let { throw UiActionException(it) }
        val s = UiTree.swipeStroke(node, snap.screenW, snap.screenH, dir, frac)
        val tt = node.t.coerceAtLeast(0); val bb = if (snap.screenH > 0) node.b.coerceAtMost(snap.screenH) else node.b
        val ay = safeTapY(tt, bb, s[1], snap.screenH); val by = safeTapY(tt, bb, s[3], snap.screenH)  // extremos fuera de las barras (edge-to-edge), como en tap
        if (!doSwipe(s[0], ay, s[2], by, durMs)) throw UiActionException("el sistema no aceptó el gesto (¿el servicio no puede deslizar?)")
        return ("{\"swiped\":{\"from\":[${s[0]},$ay],\"to\":[${s[2]},$by],\"dir\":${Json.quote(dir)},\"durMs\":$durMs," +
            "\"node\":{\"id\":${node.id},\"viewId\":${Json.quote(node.viewId)},\"cls\":${Json.quote(node.cls)}}}}").toByteArray()
    }

    /** Desliza de ([fromX],[fromY]) a ([toX],[toY]) crudos (recortados a la pantalla real), en [durMs]. */
    fun swipeXY(pkg: String, fromX: Int, fromY: Int, toX: Int, toY: Int, durMs: Long): ByteArray {
        requireFront(pkg)
        val dm = service.resources.displayMetrics
        val mx = (dm.widthPixels - 1).coerceAtLeast(0); val my = (dm.heightPixels - 1).coerceAtLeast(0)
        val ax = fromX.coerceIn(0, mx); val ay = fromY.coerceIn(0, my); val bx = toX.coerceIn(0, mx); val by = toY.coerceIn(0, my)
        if (!doSwipe(ax, ay, bx, by, durMs)) throw UiActionException("el sistema no aceptó el gesto (¿el servicio no puede deslizar?)")
        return "{\"swiped\":{\"from\":[$ax,$ay],\"to\":[$bx,$by],\"durMs\":$durMs}}".toByteArray()
    }

    private fun doSwipe(ax: Int, ay: Int, bx: Int, by: Int, durMs: Long): Boolean {
        val path = Path().apply { moveTo(ax.toFloat(), ay.toFloat()); lineTo(bx.toFloat(), by.toFloat()) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durMs)).build()
        return dispatch(g, durMs)
    }

    /** Escribe [text] en un campo (por viewId, o el que tiene el foco de entrada) y/o ejecuta una tecla/acción global [key]. */
    fun input(pkg: String, viewId: String?, text: String?, key: String?): ByteArray {
        requireFront(pkg)
        var setText = false
        if (text != null) {
            val node = if (viewId != null) findByViewId(pkg, viewId)
                else service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.packageName?.toString() == pkg }
                    ?: throw UiActionException("no hay ningún campo con el foco de entrada: toca primero el campo o pasa un viewId")
            node ?: throw UiActionException("no encuentro un campo con viewId $viewId en pantalla")
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                throw UiActionException("el campo no aceptó el texto (¿no es editable?)")
            setText = true
        }
        var keyDone = false
        if (key != null) {
            keyDone = when (val g = globals[key]) {
                null -> if (key == "enter") {
                    val f = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.packageName?.toString() == pkg }
                        ?: throw UiActionException("no hay ningún campo con el foco para enter")
                    f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else throw UiActionException("tecla desconocida: $key (usa back, home, recents, notifications o enter)")
                else -> service.performGlobalAction(g)
            }
        }
        return "{\"setText\":$setText,\"key\":${Json.quote(key)},\"keyDone\":$keyDone}".toByteArray()
    }

    /** Texto, teclas y global actions solo actúan si la ventana activa es de [pkg] (el permiso es por app). */
    private fun requireFront(pkg: String) {
        if (service.rootInActiveWindow?.packageName?.toString() != pkg) throw UiActionException("la app $pkg no está al frente")
    }

    /** Busca el nodo editable por viewId (completo `pkg:id/foo` o solo el sufijo) en las ventanas de [pkg]. */
    private fun findByViewId(pkg: String, viewId: String): AccessibilityNodeInfo? {
        val full = if (':' in viewId) viewId else "$pkg:id/${viewId.substringAfterLast('/')}"
        val roots = service.windows.orEmpty().mapNotNull { it.root }.filter { it.packageName?.toString() == pkg }
        for (root in roots) root.findAccessibilityNodeInfosByViewId(full)?.firstOrNull { it.isVisibleToUser }?.let { return it }
        return null
    }

    /** Y del toque dentro del nodo, fuera de las barras del sistema (targetSdk 35 fuerza edge-to-edge: el centro de un nodo del borde cae en la barra). */
    /** [t]..[b] ya recortados a la pantalla (intersección no vacía: la garantiza tapProblem), así que el resultado queda en [0, screenH-1]. */
    private fun safeTapY(t: Int, b: Int, cy: Int, screenH: Int): Int {
        val lo = t.coerceAtLeast(barPx("status_bar_height") + 1)
        val hi = (b - 1).let { bb -> if (screenH > 0) bb.coerceAtMost(screenH - barPx("navigation_bar_height") - 1) else bb }
        return if (lo <= hi) cy.coerceIn(lo, hi) else cy.coerceIn(t, b - 1)  // nodo entero bajo una barra: no se puede mejorar
    }

    private fun barPx(name: String): Int {
        val id = service.resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) service.resources.getDimensionPixelSize(id) else 0
    }

    private fun dispatch(gesture: GestureDescription, durMs: Long): Boolean {
        val latch = CountDownLatch(1)
        val ok = booleanArrayOf(false)
        val sent = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok[0] = true; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, android.os.Handler(service.mainLooper))
        if (!sent) return false
        // Espera la duración del gesto + margen (un swipe admite hasta 5 s). Sin respuesta el gesto puede completarse igual: decir "no aceptó" haría que se reintente y toque dos veces.
        val waitMs = durMs + 2_000
        if (!latch.await(waitMs, TimeUnit.MILLISECONDS)) throw UiActionException("el gesto se mandó pero el sistema no confirmó en ${waitMs / 1000} s: mira la pantalla antes de repetirlo (puede haberse hecho)")
        return ok[0]
    }

    private companion object { const val TAP_MS = 60L; const val LONGPRESS_MS = 600L }  // long-press > ViewConfiguration.getLongPressTimeout() (~400-500 ms)
}
