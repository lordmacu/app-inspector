package com.lordmacu.inspector.ui.inspect

import com.lordmacu.inspector.util.Json

/** [window]: capa de la ventana (mayor = más arriba). [parent] = -1 en la raíz. */
data class UiNode(
    val id: Int, val parent: Int, val depth: Int, val cls: String, val viewId: String?, val text: String?, val desc: String?,
    val l: Int, val t: Int, val r: Int, val b: Int, val clickable: Boolean, val enabled: Boolean, val visible: Boolean, val window: Int,
) {
    val area: Long get() = maxOf(0, r - l).toLong() * maxOf(0, b - t)
}

/** [screenW]/[screenH]: tamaño en píxeles de la pantalla capturada (0 = sin captura); los límites de los nodos van en esos píxeles. */
data class UiSnapshot(val pkg: String, val ts: Long, val nodes: List<UiNode>, val truncated: Boolean, val screenW: Int = 0, val screenH: Int = 0)

object UiTree {
    /** Ventana de más arriba, luego el nodo más profundo, luego el de menor área. Los invisibles no cuentan. */
    fun hitTest(s: UiSnapshot, x: Int, y: Int): UiNode? = s.nodes
        .filter { it.visible && x >= it.l && x < it.r && y >= it.t && y < it.b }
        .sortedWith(compareByDescending<UiNode> { it.window }.thenByDescending { it.depth }.thenBy { it.area })
        .firstOrNull()

    /** Desde la raíz hasta el padre del nodo (sin incluirlo). */
    fun ancestors(s: UiSnapshot, id: Int): List<UiNode> {
        val byId = s.nodes.associateBy { it.id }
        val out = ArrayList<UiNode>()
        var p = byId[id]?.parent ?: return out
        while (p >= 0 && out.size <= s.nodes.size) { val n = byId[p] ?: break; out += n; p = n.parent }
        return out.asReversed()
    }

    fun children(s: UiSnapshot, id: Int): List<UiNode> = s.nodes.filter { it.parent == id }

    /** Nodo por su id del árbol (el que trae `ui`). */
    fun byId(s: UiSnapshot, id: Int): UiNode? = s.nodes.firstOrNull { it.id == id }

    /** Primer nodo visible con ese viewId: admite el nombre completo (`pkg:id/foo`) o solo el sufijo (`foo`). */
    fun byViewId(s: UiSnapshot, viewId: String): UiNode? =
        s.nodes.firstOrNull { it.visible && it.viewId != null && (it.viewId == viewId || it.viewId.endsWith("/$viewId")) }

    /** Resuelve por id del nodo o por viewId (centro del bounds en [center]). */
    fun resolve(s: UiSnapshot, viewId: String?, id: Int?): UiNode? =
        if (id != null) byId(s, id) else viewId?.let { byViewId(s, it) }

    /** Centro del bounds del nodo, en píxeles de pantalla (para tocar ahí). */
    fun center(n: UiNode): Pair<Int, Int> = (n.l + n.r) / 2 to (n.t + n.b) / 2

    /** Punto de toque: centro de la intersección de los bounds con la pantalla (0..screenW-1, 0..screenH-1; sin tamaño, solo se recorta por 0). */
    fun tapPoint(n: UiNode, screenW: Int, screenH: Int): Pair<Int, Int> {
        val l = n.l.coerceAtLeast(0); val t = n.t.coerceAtLeast(0)
        val r = if (screenW > 0) n.r.coerceAtMost(screenW) else n.r
        val b = if (screenH > 0) n.b.coerceAtMost(screenH) else n.b
        return (l + r) / 2 to (t + b) / 2
    }

    /** Trazo de deslizamiento desde el centro del nodo (recortado a la pantalla, como [tapPoint]) en [dir] (`up`/`down`/
     *  `left`/`right` = la dirección del DEDO; para scrollear una lista hacia abajo el dedo va `up`), recorriendo [frac]
     *  (0.05..1.0) del tamaño del nodo en ese eje. Devuelve `[ax, ay, bx, by]` en píxeles; los dos extremos quedan dentro
     *  del nodo recortado. Puro. */
    fun swipeStroke(n: UiNode, screenW: Int, screenH: Int, dir: String, frac: Double): IntArray {
        val l = n.l.coerceAtLeast(0); val t = n.t.coerceAtLeast(0)
        val r = if (screenW > 0) n.r.coerceAtMost(screenW) else n.r
        val b = if (screenH > 0) n.b.coerceAtMost(screenH) else n.b
        val cx = (l + r) / 2; val cy = (t + b) / 2
        val f = frac.coerceIn(0.05, 1.0)
        return if (dir == "up" || dir == "down") {
            val half = (((b - t) * f).toInt().coerceAtLeast(2)) / 2
            val lo = (cy - half).coerceAtLeast(t); val hi = (cy + half).coerceAtMost(b - 1)
            if (dir == "up") intArrayOf(cx, hi, cx, lo) else intArrayOf(cx, lo, cx, hi)
        } else {  // left/right
            val half = (((r - l) * f).toInt().coerceAtLeast(2)) / 2
            val lo = (cx - half).coerceAtLeast(l); val hi = (cx + half).coerceAtMost(r - 1)
            if (dir == "left") intArrayOf(hi, cy, lo, cy) else intArrayOf(lo, cy, hi, cy)
        }
    }

    /** Por qué un nodo no se puede tocar (null = se puede): invisible, bounds vacíos o fuera de la pantalla. */
    fun tapProblem(n: UiNode, screenW: Int, screenH: Int): String? = when {
        !n.visible -> "el nodo ${n.id} no está visible (tapado o recortado): desplázalo o ábrelo primero"
        n.r <= n.l || n.b <= n.t -> "el nodo ${n.id} tiene bounds vacíos (${n.r - n.l}x${n.b - n.t}): no hay dónde tocar"
        n.r <= 0 || n.b <= 0 || (screenW > 0 && n.l >= screenW) || (screenH > 0 && n.t >= screenH) -> "el nodo ${n.id} está fuera de la pantalla: desplázalo primero"
        else -> null
    }

    /** Inverso de [toJson]. */
    fun fromJson(json: String): UiSnapshot {
        val o = org.json.JSONObject(json)
        fun str(n: org.json.JSONObject, k: String) = if (n.isNull(k)) null else n.getString(k)
        val a = o.getJSONArray("nodes")
        val nodes = List(a.length()) { i ->
            val n = a.getJSONObject(i)
            UiNode(
                n.getInt("id"), n.getInt("parent"), n.getInt("depth"), n.getString("cls"), str(n, "viewId"), str(n, "text"), str(n, "desc"),
                n.getInt("l"), n.getInt("t"), n.getInt("r"), n.getInt("b"),
                n.getBoolean("clickable"), n.getBoolean("enabled"), n.getBoolean("visible"), n.getInt("window"),
            )
        }
        return UiSnapshot(o.getString("pkg"), o.getLong("ts"), nodes, o.getBoolean("truncated"), o.optInt("screenW", 0), o.optInt("screenH", 0))
    }

    fun toJson(s: UiSnapshot): String = buildString {
        append("{\"pkg\":").append(Json.quote(s.pkg)).append(",\"ts\":").append(s.ts)
            .append(",\"truncated\":").append(s.truncated).append(",\"screenW\":").append(s.screenW).append(",\"screenH\":").append(s.screenH).append(",\"nodes\":[")
        s.nodes.forEachIndexed { i, n ->
            if (i > 0) append(',')
            append("{\"id\":").append(n.id).append(",\"parent\":").append(n.parent).append(",\"depth\":").append(n.depth)
                .append(",\"window\":").append(n.window).append(",\"cls\":").append(Json.quote(n.cls))
                .append(",\"viewId\":").append(Json.quote(n.viewId)).append(",\"text\":").append(Json.quote(n.text))
                .append(",\"desc\":").append(Json.quote(n.desc))
                .append(",\"l\":").append(n.l).append(",\"t\":").append(n.t).append(",\"r\":").append(n.r).append(",\"b\":").append(n.b)
                .append(",\"clickable\":").append(n.clickable).append(",\"enabled\":").append(n.enabled)
                .append(",\"visible\":").append(n.visible).append('}')
        }
        append("]}")
    }
}
