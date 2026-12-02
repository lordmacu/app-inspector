package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.wire.AgentMessage

data class MethodStat(val key: Long, val calls: Long, val totalNs: Long, val selfNs: Long, val maxNs: Long, val threw: Long)

/** Nodo del árbol por (padre, método) y por hilo. [open] = alguna invocación se cerró sin su `Exit` real (fin de sesión o salida perdida). */
data class CallNode(
    val id: Int, val parent: Int, val tid: Int, val key: Long,
    var calls: Long, var totalNs: Long, var selfNs: Long, var open: Boolean,
)

/** Una invocación larga (para los tirones). */
data class FrameSpan(val tid: Int, val key: Long, val depth: Int, val startTs: Long, val endTs: Long)

/** [framesDropped]: marcos largos que no cupieron en el tope [CallTreeBuilder] `maxFrames`. */
data class Profile(
    val methods: Map<Long, MethodStat>, val nodes: List<CallNode>, val othersNode: Int?, val frames: List<FrameSpan>,
    val framesDropped: Int = 0,
)

/**
 * Árbol de llamadas y tiempos desde `Enter`/`Exit`. Cada hilo lleva su pila; se resincroniza por `depth`: un `Enter`
 * a profundidad d cierra (en su `ts`, marcado `open`) todo marco con depth >= d; un `Exit` a profundidad d cierra los
 * marcos más profundos igual y luego el suyo; un `Exit` sin marco (su `Enter` fue anterior a la captura) se ignora.
 * Recursión: `totalNs` por método suma solo la invocación más externa; `selfNs` suma todas.
 *
 * Complejidad: O(1) amortizado por evento (cada marco entra y sale una vez); memoria O([maxNodes] + [maxFrames] +
 * pila viva por hilo). Pasados [maxNodes] nodos distintos, lo nuevo se acumula en un único nodo "otros"
 * ([Profile.othersNode]); los tiempos por método (`methods`) no pierden nada. Solo se guardan como [FrameSpan] los
 * marcos de >= [frameMinNs] (la mitad del umbral de tirón: nada más puede ser responsable de uno), hasta [maxFrames];
 * con [mainTid] solo los de ese hilo (los tirones son del principal: un hilo de fondo ruidoso no agota el cupo).
 * En el nodo "otros" `totalNs` no suma los anidados dentro de otro "otros" (sin doble conteo); recursión ahí no se descuenta.
 * Semántica del agente (verificada en agent.cpp): `depth` es 0-based por hilo (Enter lleva el valor previo al incremento,
 * Exit el posterior al decremento = el del Enter), MethodExit llega también al desenrollar una excepción (`threw`).
 */
class CallTreeBuilder(
    private val maxNodes: Int = 50_000, private val frameMinNs: Long = DEFAULT_FRAME_MIN_NS, private val maxFrames: Int = 100_000,
    private val mainTid: Int? = null,
) {
    init { require(frameMinNs > 0 && maxNodes > 0 && maxFrames >= 0) }

    private class Frame(val node: Int, val key: Long, val depth: Int, val start: Long) { var childNs = 0L }
    private class ThreadState { val stack = ArrayList<Frame>(); val active = HashMap<Long, Int>(); var lastTs = Long.MIN_VALUE }
    private class MStat(val key: Long) { var calls = 0L; var total = 0L; var self = 0L; var max = 0L; var threw = 0L }
    private data class ChildKey(val parent: Int, val tid: Int, val key: Long)

    private val threads = HashMap<Int, ThreadState>()
    private val stats = HashMap<Long, MStat>()
    private val nodes = ArrayList<CallNode>()
    private val index = HashMap<ChildKey, Int>()
    private val frames = ArrayList<FrameSpan>()
    private var framesDropped = 0
    private var others = -1

    @Suppress("UNUSED_PARAMETER")
    fun feed(seq: Long, m: AgentMessage) {
        when (m) {
            is AgentMessage.Enter -> enter(m)
            is AgentMessage.Exit -> exit(m)
            else -> Unit
        }
    }

    private fun enter(m: AgentMessage.Enter) {
        val t = threads.getOrPut(m.tid) { ThreadState() }
        t.lastTs = maxOf(t.lastTs, m.ts)
        while (t.stack.isNotEmpty() && t.stack.last().depth >= m.depth) close(m.tid, t, m.ts, lost = true, threw = false)
        val parent = t.stack.lastOrNull()?.node ?: -1
        t.stack += Frame(nodeFor(parent, m.tid, m.key), m.key, m.depth, m.ts)
        t.active.merge(m.key, 1, Int::plus)
    }

    private fun exit(m: AgentMessage.Exit) {
        val t = threads[m.tid] ?: return
        t.lastTs = maxOf(t.lastTs, m.ts)
        while (t.stack.isNotEmpty() && t.stack.last().depth > m.depth) close(m.tid, t, m.ts, lost = true, threw = false)
        val top = t.stack.lastOrNull() ?: return
        if (top.depth < m.depth) return  // su Enter no se vio
        // Misma profundidad pero otro método: el Exit de `top` se perdió y este es de un Enter perdido.
        if (top.key == m.key) close(m.tid, t, m.ts, lost = false, threw = m.threw)
        else close(m.tid, t, m.ts, lost = true, threw = false)
    }

    private fun nodeFor(parent: Int, tid: Int, key: Long): Int {
        if (parent >= 0 && parent == others) return others
        return index.getOrPut(ChildKey(parent, tid, key)) {
            if (nodes.size >= maxNodes) return othersId()
            CallNode(nodes.size, parent, tid, key, 0, 0, 0, false).also { nodes += it }.id
        }
    }

    private fun othersId(): Int {
        if (others < 0) { others = nodes.size; nodes += CallNode(others, -1, 0, 0, 0, 0, 0, false) }
        return others
    }

    private fun close(tid: Int, t: ThreadState, end: Long, lost: Boolean, threw: Boolean) {
        val f = t.stack.removeAt(t.stack.size - 1)
        val left = (t.active[f.key] ?: 1) - 1
        if (left <= 0) t.active.remove(f.key) else t.active[f.key] = left
        val dur = (end - f.start).coerceAtLeast(0)
        val self = (dur - f.childNs).coerceAtLeast(0)
        val parent = t.stack.lastOrNull()
        parent?.let { it.childNs += dur }
        val s = stats.getOrPut(f.key) { MStat(f.key) }
        s.calls++; s.self += self; if (dur > s.max) s.max = dur; if (threw) s.threw++
        if (left <= 0) s.total += dur  // ya no queda otra invocación de este método en la pila
        val nestedOthers = f.node == others && parent?.node == others
        nodes[f.node].let { it.calls++; if (!nestedOthers) it.totalNs += dur; it.selfNs += self; if (lost) it.open = true }
        if (dur >= frameMinNs && (mainTid == null || tid == mainTid)) {
            if (frames.size < maxFrames) frames += FrameSpan(tid, f.key, f.depth, f.start, end) else framesDropped++
        }
    }

    /**
     * Cierra lo abierto (`open = true`) en el último `ts` visto de cada hilo, o en [endTs] si es mayor (fin de sesión: un
     * hilo bloqueado dentro de un marco no queda subestimado). Se puede seguir alimentando después.
     */
    fun finish(endTs: Long? = null): Profile {
        for ((tid, t) in threads) while (t.stack.isNotEmpty()) close(tid, t, maxOf(t.lastTs, endTs ?: Long.MIN_VALUE), lost = true, threw = false)
        return Profile(
            stats.mapValues { (_, s) -> MethodStat(s.key, s.calls, s.total, s.self, s.max, s.threw) },
            nodes.map { it.copy() }, others.takeIf { it >= 0 }, frames.sortedBy { it.startTs }, framesDropped,
        )
    }

    companion object { const val DEFAULT_FRAME_MIN_NS = 8_000_000L }
}
