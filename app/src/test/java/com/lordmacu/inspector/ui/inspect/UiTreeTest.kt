package com.lordmacu.inspector.ui.inspect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UiTreeTest {
    private fun n(id: Int, parent: Int, depth: Int, l: Int, t: Int, r: Int, b: Int, visible: Boolean = true, window: Int = 0, viewId: String? = null) =
        UiNode(id, parent, depth, "v$id", viewId, null, null, l, t, r, b, false, true, visible, window)

    private fun snap(vararg nodes: UiNode) = UiSnapshot("com.x", 0, nodes.toList(), false)

    @Test fun hitTestPicksDeepest() {
        val s = snap(n(0, -1, 0, 0, 0, 100, 100), n(1, 0, 1, 0, 0, 100, 100), n(2, 1, 2, 10, 10, 90, 90))
        assertEquals(2, UiTree.hitTest(s, 50, 50)?.id)
        assertEquals(1, UiTree.hitTest(s, 5, 5)?.id)
    }

    @Test fun tieGoesToSmallestArea() {
        val s = snap(n(0, -1, 0, 0, 0, 100, 100), n(1, 0, 1, 0, 0, 100, 100), n(2, 0, 1, 40, 40, 60, 60))
        assertEquals(2, UiTree.hitTest(s, 50, 50)?.id)
    }

    @Test fun invisibleNodesIgnored() {
        val s = snap(n(0, -1, 0, 0, 0, 100, 100), n(1, 0, 1, 0, 0, 100, 100, visible = false))
        assertEquals(0, UiTree.hitTest(s, 50, 50)?.id)
        assertNull(UiTree.hitTest(s, 500, 5))
    }

    @Test fun topWindowWins() {
        val s = snap(n(0, -1, 0, 0, 0, 100, 100, window = 1), n(1, 0, 5, 0, 0, 100, 100, window = 1), n(2, -1, 0, 0, 0, 100, 100, window = 3))
        assertEquals(2, UiTree.hitTest(s, 50, 50)?.id)
    }

    @Test fun ancestorsRootFirst() {
        val s = snap(n(0, -1, 0, 0, 0, 9, 9), n(1, 0, 1, 0, 0, 9, 9), n(2, 1, 2, 0, 0, 9, 9))
        assertEquals(listOf(0, 1), UiTree.ancestors(s, 2).map { it.id })
        assertEquals(emptyList<UiNode>(), UiTree.ancestors(s, 0))
        assertEquals(listOf(1), UiTree.children(s, 0).map { it.id })
    }

    @Test fun resolvesByIdAndViewIdToCenter() {
        val s = snap(
            n(0, -1, 0, 0, 0, 100, 100),
            n(1, 0, 1, 10, 20, 50, 60, viewId = "com.x:id/boton"),
            n(2, 0, 1, 0, 0, 100, 100, visible = false, viewId = "com.x:id/oculto"),
        )
        assertEquals(1, UiTree.byId(s, 1)?.id)
        assertNull(UiTree.byId(s, 9))
        // nombre completo y solo el sufijo resuelven el mismo nodo
        assertEquals(1, UiTree.byViewId(s, "com.x:id/boton")?.id)
        assertEquals(1, UiTree.byViewId(s, "boton")?.id)
        // un nodo invisible no se resuelve por viewId (no se puede tocar)
        assertNull(UiTree.byViewId(s, "oculto"))
        // resolve prefiere el id cuando viene; el centro es el medio del bounds
        assertEquals(1, UiTree.resolve(s, "otro", 1)?.id)
        assertEquals(30 to 40, UiTree.center(UiTree.byId(s, 1)!!))
    }

    @Test fun tapProblemRejectsUntappableNodes() {
        val ok = n(1, 0, 1, 10, 20, 50, 60)
        assertNull(UiTree.tapProblem(ok, 100, 100))
        assertNotNull(UiTree.tapProblem(n(2, 0, 1, 10, 20, 50, 60, visible = false), 100, 100))   // tapado/recortado
        assertNotNull(UiTree.tapProblem(n(3, 0, 1, 10, 20, 50, 20), 100, 100))                    // alto 0
        assertNotNull(UiTree.tapProblem(n(4, 0, 1, 30, 20, 30, 60), 100, 100))                    // ancho 0
        assertNotNull(UiTree.tapProblem(n(5, 0, 1, -40, -50, -10, -5), 100, 100))                 // fuera por arriba/izquierda
        assertNotNull(UiTree.tapProblem(n(6, 0, 1, 10, 150, 50, 190), 100, 100))                  // fuera por abajo
        assertNull(UiTree.tapProblem(ok, 0, 0))                                                   // sin tamaño de pantalla: no se valida contra él
    }

    @Test fun tapPointIsInsideScreenAndNode() {
        // carrusel: item medio fuera por la izquierda (l=-100, r=10) -> x dentro de 0..9
        val a = UiTree.tapPoint(n(1, 0, 1, -100, 20, 10, 60), 100, 100)
        assertEquals(40, a.second)
        assertEquals(5, a.first)
        // nodo bajo la barra (t=-100, b=10): y dentro de 0..9, no negativa
        val b = UiTree.tapPoint(n(2, 0, 1, 10, -100, 50, 10), 100, 100)
        assertEquals(30, b.first); assertEquals(5, b.second)
        // se sale por la derecha/abajo: recorta a la pantalla
        val c = UiTree.tapPoint(n(3, 0, 1, 90, 90, 200, 200), 100, 100)
        assertEquals(95, c.first); assertEquals(95, c.second)
        // sin tamaño de pantalla: solo recorta por 0
        assertEquals(30 to 40, UiTree.tapPoint(n(4, 0, 1, 10, 20, 50, 60), 0, 0))
    }

    @Test fun swipeStrokeGoesTowardDirInsideNode() {
        val node = n(1, 0, 1, 20, 100, 120, 300)  // 100 ancho x 200 alto, centro (70, 200)
        // dir = dirección del dedo. up: empieza abajo del centro y termina arriba (ay > by)
        val up = UiTree.swipeStroke(node, 1000, 1000, "up", 0.5)
        assertEquals(70, up[0]); assertEquals(70, up[2])          // x del centro, sin moverse
        assertEquals(true, up[1] > up[3])                          // baja->sube
        assertEquals(250, up[1]); assertEquals(150, up[3])         // ±half (travel=100) del centro 200
        val down = UiTree.swipeStroke(node, 1000, 1000, "down", 0.5)
        assertEquals(150, down[1]); assertEquals(250, down[3])     // invertido
        val left = UiTree.swipeStroke(node, 1000, 1000, "left", 0.5)
        assertEquals(200, left[1]); assertEquals(200, left[3])     // y del centro
        assertEquals(true, left[0] > left[2])
        val right = UiTree.swipeStroke(node, 1000, 1000, "right", 1.0)
        // frac 1.0: travel = ancho 100, half 50 -> de l(20) a r-1(119) pasando por el centro
        assertEquals(20, right[0]); assertEquals(119, right[2])
    }

    @Test fun swipeStrokeNeverCollapsesToATapOnSmallNodeOrSmallFrac() {
        val s = UiTree.swipeStroke(n(1, 0, 1, 20, 100, 120, 110), 1000, 1000, "up", 0.05)  // 10 px de alto x 5 % = 0
        assertEquals(true, s[1] != s[3])
        val h = UiTree.swipeStroke(n(1, 0, 1, 20, 100, 30, 300), 1000, 1000, "left", 0.05)
        assertEquals(true, h[0] != h[2])
    }

    @Test fun swipeStrokeClampsToScreenAndStaysInNode() {
        // nodo que se sale por abajo (b=500 > screenH 300): recorta a la pantalla antes de calcular
        val node = n(1, 0, 1, 0, 0, 100, 500)
        val up = UiTree.swipeStroke(node, 100, 300, "up", 1.0)
        assertEquals(true, up[1] in 0..299 && up[3] in 0..299)
        assertEquals(true, up[3] >= 0 && up[1] <= 299)
    }

    @Test fun jsonRoundTrip() {
        val a = UiNode(0, -1, 0, "android.widget.Button", "com.x:id/ir", "Ir \"a\"\n\\ ñ", null, 1, 2, 30, 40, true, false, true, 3)
        val s = UiSnapshot("com.x", 123456789012L, listOf(a, n(1, 0, 1, 0, 0, 5, 5)), true, 1080, 2400)
        assertEquals(s, UiTree.fromJson(UiTree.toJson(s)))
    }

    @Test fun jsonNullsAndMissingScreenSize() {
        val s = UiSnapshot("com.x", 1, listOf(n(0, -1, 0, 0, 0, 5, 5)), false)
        val back = UiTree.fromJson(UiTree.toJson(s))
        assertEquals(s, back)
        assertNull(back.nodes[0].viewId)
        // árbol guardado por una versión sin screenW/screenH
        assertEquals(0, UiTree.fromJson("{\"pkg\":\"p.q\",\"ts\":1,\"truncated\":false,\"nodes\":[]}").screenW)
    }
}
