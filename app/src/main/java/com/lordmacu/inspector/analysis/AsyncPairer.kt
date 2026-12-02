package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import java.util.PriorityQueue

/**
 * Traspaso entre hilos. [kind]: `msg`, `exec`, `thread`, `co`. [runEnd] null = no se vio el cierre.
 * [postTid] = -1: ejecución sin publicación conocida (mensaje del sistema, post anterior al attach); `postTs` = `runStart`.
 */
data class AsyncEdge(val kind: String, val key: Long, val postTid: Int, val postTs: Long, val runTid: Int, val runStart: Long, val runEnd: Long?)

/**
 * Empareja publicación → ejecución a partir de los ganchos `async.*`. El agente drena por hilo, así que `hooks.seq`
 * puede traer un `run` antes que su `post`: los eventos se REORDENAN por `ts` con una ventana de [REORDER_NS] (min-heap;
 * salen cuando el `ts` más nuevo visto los supera en la ventana, o con [flush]); el procesamiento es por `ts`.
 *
 * Emparejado: `msg` guarda solo la ÚLTIMA publicación por hash (un `Message` no puede estar encolado dos veces; un post
 * cancelado no contamina); `exec`/`co`/`thread` son FIFO por (tipo, hash) y descartan publicaciones de más de
 * [MAX_POST_AGE_NS]. Una ejecución sin publicación se emite igual con `postTid = -1`.
 * Cierre de `async.msg.run`/`async.co.run` (retorno) por hilo con una pila (no por hash; anidados bien); `exec.run` abre y
 * `exec.done` cierra en el mismo hilo (si llega otro `run` sin `done`, el anterior sale con `runEnd = null`);
 * `thread.begin/end` por hash del hilo.
 * Los pares salen al CERRAR; [finish] vacía la ventana y emite lo abierto con `runEnd = null`.
 *
 * Memoria acotada: [MAX_HELD] eventos en la ventana, [MAX_PENDING_PER_KEY] publicaciones por clave, [MAX_KEYS] claves
 * (al pasarlo se descarta lo pendiente; colisiones de hash: FIFO por clave), [MAX_OPEN] ejecuciones abiertas por hilo (más
 * allá solo se cuenta, para que los retornos sigan alineados). O(log MAX_HELD) por evento.
 */
class AsyncPairer {
    private class Post(val tid: Int, val ts: Long)
    private class Open(val kind: String, val key: Long, val post: Post, val start: Long, val tid: Int)
    private class Held(val n: Long, val def: AgentMessage.HookDef, val h: AgentMessage.Hook)
    private class Stack { val items = ArrayList<Open>(); var overflow = 0 }

    private val heap = PriorityQueue<Held>(compareBy<Held>({ it.h.ts }, { it.n }))
    private var counter = 0L
    private var maxTs = Long.MIN_VALUE
    private val pending = HashMap<Pair<String, Long>, ArrayDeque<Post>>()
    private val stacks = HashMap<Int, Stack>()              // msg/co
    private val openExec = HashMap<Int, Open>()             // exec: una por hilo
    private val openThread = HashMap<Long, Open>()          // thread: por hash

    fun feed(def: AgentMessage.HookDef, h: AgentMessage.Hook): List<AsyncEdge> {
        if (def.category != "async") return emptyList()
        heap += Held(counter++, def, h)
        if (h.ts > maxTs) maxTs = h.ts
        val out = ArrayList<AsyncEdge>()
        while (heap.isNotEmpty() && (maxTs - heap.peek().h.ts >= REORDER_NS || heap.size > MAX_HELD)) {
            val e = heap.poll()
            process(e.def, e.h, out)
        }
        return out
    }

    /**
     * Seguro tras CADA lote del indexador incremental: procesa los eventos retenidos con `ts < untilTs - REORDER_NS` (nada
     * más viejo puede llegar ya, dado el desorden máximo) y devuelve sus pares cerrados. Conserva pilas y ejecuciones abiertas.
     * `untilTs` = mayor `ts` visto en la lectura (o el reloj actual en una sesión viva).
     */
    fun drain(untilTs: Long): List<AsyncEdge> {
        val out = ArrayList<AsyncEdge>()
        while (heap.isNotEmpty() && heap.peek().h.ts < untilTs - REORDER_NS) {
            val e = heap.poll()
            process(e.def, e.h, out)
        }
        return out
    }

    /**
     * FIN DE SESIÓN (llamar UNA vez, no por lote): vacía la ventana, cierra lo abierto con `runEnd = null` y limpia pilas.
     * Con el indexador incremental: `feed` por gancho, `drain` por lote, `finish` solo al cerrar la sesión; los pares pueden
     * llegar con hasta [REORDER_NS] de retraso respecto al gancho que los cierra.
     */
    fun finish(): List<AsyncEdge> {
        val out = ArrayList<AsyncEdge>()
        while (heap.isNotEmpty()) {
            val e = heap.poll()
            process(e.def, e.h, out)
        }
        val open = ArrayList<AsyncEdge>()
        for (s in stacks.values) for (o in s.items) open += edge(o, null)
        open += openExec.values.map { edge(it, null) }
        open += openThread.values.map { edge(it, null) }
        stacks.clear(); openExec.clear(); openThread.clear()
        return out + open.sortedBy { it.runStart }
    }

    private fun process(def: AgentMessage.HookDef, h: AgentMessage.Hook, out: MutableList<AsyncEdge>) {
        val hash = (h.values.firstOrNull() as? WireValue.Obj)?.hash?.toLong()?.and(0xFFFFFFFFL)
        when (def.name) {
            "async.msg.post" -> post("msg", hash, h)
            "async.exec.post" -> post("exec", hash, h)
            "async.thread.start" -> post("thread", hash, h)
            "async.co.post" -> post("co", hash, h)
            "async.msg.run" -> scoped("msg", hash, h, out)
            "async.co.run" -> scoped("co", hash, h, out)
            "async.exec.run" -> if (hash != null) {
                openExec.put(h.tid, Open("exec", hash, take("exec", hash, h.ts), h.ts, h.tid))?.let { out += edge(it, null) }
            }
            "async.exec.done" -> openExec.remove(h.tid)?.let { out += edge(it, h.ts) }
            "async.thread.begin" -> {
                val k = h.objId and 0xFFFFFFFFL
                openThread.put(k, Open("thread", k, take("thread", k, h.ts), h.ts, h.tid))?.let { out += edge(it, null) }
            }
            "async.thread.end" -> openThread.remove(h.objId and 0xFFFFFFFFL)?.let { out += edge(it, h.ts) }
        }
    }

    private fun post(kind: String, hash: Long?, h: AgentMessage.Hook) {
        if (hash == null || h.phase != 0) return
        if (pending.size >= MAX_KEYS) pending.clear()
        val q = pending.getOrPut(kind to hash) { ArrayDeque() }
        if (kind == "msg") q.clear()  // un Message no está encolado dos veces: vale el último post
        if (q.size >= MAX_PENDING_PER_KEY) q.removeFirst()
        q.addLast(Post(h.tid, h.ts))
    }

    /** Publicación pendiente más antigua y vigente; sin ella, un `Post` desconocido (tid -1) en `runTs`. */
    private fun take(kind: String, key: Long, runTs: Long): Post {
        val q = pending[kind to key]
        if (q != null) {
            if (kind != "msg") while (q.isNotEmpty() && runTs - q.first().ts > MAX_POST_AGE_NS) q.removeFirst()
            if (q.isNotEmpty() && q.first().ts <= runTs) {
                val p = q.removeFirst()
                if (q.isEmpty()) pending.remove(kind to key)
                return p
            }
            if (q.isEmpty()) pending.remove(kind to key)
        }
        return Post(-1, runTs)
    }

    private fun scoped(kind: String, hash: Long?, h: AgentMessage.Hook, out: MutableList<AsyncEdge>) {
        val st = stacks.getOrPut(h.tid) { Stack() }
        if (h.phase == 0) {
            if (st.items.size >= MAX_OPEN) { st.overflow++; return }
            st.items += Open(kind, hash ?: 0, if (hash != null) take(kind, hash, h.ts) else Post(-1, h.ts), h.ts, h.tid)
            return
        }
        if (st.overflow > 0) { st.overflow--; return }
        st.items.removeLastOrNull()?.let { out += edge(it, h.ts) }
    }

    private fun edge(o: Open, end: Long?) = AsyncEdge(o.kind, o.key, o.post.tid, o.post.ts, o.tid, o.start, end)

    companion object {
        const val REORDER_NS = 100_000_000L
        const val MAX_POST_AGE_NS = 30_000_000_000L
        const val MAX_HELD = 100_000
        const val MAX_PENDING_PER_KEY = 16
        const val MAX_KEYS = 100_000
        const val MAX_OPEN = 256
    }
}
