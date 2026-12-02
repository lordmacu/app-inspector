package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/** Traspaso entre hilos. [kind]: `msg`, `exec`, `thread`, `co`. [runEnd] null = no se vio el cierre. */
data class AsyncEdge(val kind: String, val key: Long, val postTid: Int, val postTs: Long, val runTid: Int, val runStart: Long, val runEnd: Long?)

/**
 * Empareja publicación → ejecución a partir de los ganchos `async.*` (en orden de `hooks.seq`). Una ejecución toma la
 * publicación pendiente MÁS ANTIGUA con el mismo (tipo, hash) cuyo `ts` no la supere (un `Message` reciclado con el
 * mismo hash queda bien: post@t1, run@t2, post@t3, run@t4 → dos pares). Una ejecución sin publicación se ignora.
 * El cierre de `async.msg.run`/`async.co.run` (retorno) se asocia por hilo con una pila, no por hash.
 * `exec`: `exec.run` abre y `exec.done` cierra en el mismo hilo; `thread`: `thread.start` publica (hash de `this`),
 * `thread.begin`/`thread.end` (objId = hash del hilo) ejecutan.
 * Los pares se emiten al CERRAR (orden de `runEnd`, no de `runStart`); [flush] emite lo abierto con `runEnd = null`.
 *
 * Memoria acotada: máx. [MAX_PENDING_PER_KEY] publicaciones por clave (se pierde la más vieja), [MAX_KEYS] claves
 * pendientes (al pasarlo se descarta todo lo pendiente) y [MAX_OPEN] ejecuciones abiertas por hilo. O(1) por evento.
 */
class AsyncPairer {
    private class Post(val tid: Int, val ts: Long)
    private class Open(val kind: String, val key: Long, val post: Post, val start: Long, val tid: Int)

    private val pending = HashMap<Pair<String, Long>, ArrayDeque<Post>>()
    private val stacks = HashMap<Int, ArrayList<Open?>>()   // msg/co: null = ejecución sin publicación (solo para casar el retorno)
    private val openExec = HashMap<Int, Open>()             // exec: una por hilo
    private val openThread = HashMap<Long, Open>()          // thread: por hash

    fun feed(def: AgentMessage.HookDef, h: AgentMessage.Hook): List<AsyncEdge> {
        if (def.category != "async") return emptyList()
        val hash = (h.values.firstOrNull() as? WireValue.Obj)?.hash?.toLong()?.and(0xFFFFFFFFL)
        return when (def.name) {
            "async.msg.post" -> post("msg", hash, h)
            "async.exec.post" -> post("exec", hash, h)
            "async.thread.start" -> post("thread", hash, h)
            "async.co.post" -> post("co", hash, h)
            "async.msg.run" -> scoped("msg", hash, h)
            "async.co.run" -> scoped("co", hash, h)
            "async.exec.run" -> {
                if (hash != null) take("exec", hash, h.ts)?.let { openExec[h.tid] = Open("exec", hash, it, h.ts, h.tid) }
                emptyList()
            }
            "async.exec.done" -> openExec.remove(h.tid)?.let { listOf(edge(it, h.ts)) } ?: emptyList()
            "async.thread.begin" -> {
                val k = h.objId and 0xFFFFFFFFL
                take("thread", k, h.ts)?.let { openThread[k] = Open("thread", k, it, h.ts, h.tid) }
                emptyList()
            }
            "async.thread.end" -> openThread.remove(h.objId and 0xFFFFFFFFL)?.let { listOf(edge(it, h.ts)) } ?: emptyList()
            else -> emptyList()
        }
    }

    /** Lo que sigue abierto (sin cierre visto), con `runEnd = null`. Vacía el estado de ejecuciones abiertas. */
    fun flush(): List<AsyncEdge> {
        val out = ArrayList<AsyncEdge>()
        for (s in stacks.values) for (o in s) if (o != null) out += edge(o, null)
        out += openExec.values.map { edge(it, null) }
        out += openThread.values.map { edge(it, null) }
        stacks.clear(); openExec.clear(); openThread.clear()
        return out.sortedBy { it.runStart }
    }

    private fun post(kind: String, hash: Long?, h: AgentMessage.Hook): List<AsyncEdge> {
        if (hash == null || h.phase != 0) return emptyList()
        if (pending.size >= MAX_KEYS) pending.clear()
        val q = pending.getOrPut(kind to hash) { ArrayDeque() }
        if (q.size >= MAX_PENDING_PER_KEY) q.removeFirst()
        q.addLast(Post(h.tid, h.ts))
        return emptyList()
    }

    private fun take(kind: String, key: Long, runTs: Long): Post? {
        val q = pending[kind to key] ?: return null
        if (q.isEmpty() || q.first().ts > runTs) return null
        val p = q.removeFirst()
        if (q.isEmpty()) pending.remove(kind to key)
        return p
    }

    private fun scoped(kind: String, hash: Long?, h: AgentMessage.Hook): List<AsyncEdge> {
        val st = stacks.getOrPut(h.tid) { ArrayList() }
        if (h.phase == 0) {
            val post = if (hash != null) take(kind, hash, h.ts) else null
            if (st.size < MAX_OPEN) st += post?.let { Open(kind, hash!!, it, h.ts, h.tid) }
            return emptyList()
        }
        val o = st.removeLastOrNull() ?: return emptyList()
        return o?.let { listOf(edge(it, h.ts)) } ?: emptyList()
    }

    private fun edge(o: Open, end: Long?) = AsyncEdge(o.kind, o.key, o.post.tid, o.post.ts, o.tid, o.start, end)

    companion object {
        const val MAX_PENDING_PER_KEY = 16
        const val MAX_KEYS = 100_000
        const val MAX_OPEN = 256
    }
}
