package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.isActive

/** [src]: 0 traza (`events`), 1 gancho (`hooks`). [role]: 0..254 argN o índice de valor, 255 retorno, 256 this/objId. */
data class ObjRef(val hash: Int, val src: Int, val role: Int)

object ObjectIndex {
    const val ROLE_RETURN = 255
    const val ROLE_THIS = 256

    @PublishedApi internal fun hashOf(v: WireValue): Int? = when (v) {
        is WireValue.Obj -> v.hash
        is WireValue.Arr -> v.hash
        else -> null
    }

    fun refs(m: AgentMessage): List<ObjRef> = buildList { forEachRef(m) { h, src, role -> add(ObjRef(h, src, role)) } }

    /** Recorre las referencias sin asignar listas (camino caliente del grabador). */
    inline fun forEachRef(m: AgentMessage, f: (hash: Int, src: Int, role: Int) -> Unit) {
        when (m) {
            is AgentMessage.Enter -> for (i in m.args.indices) {
                if (i > 254) break
                hashOf(m.args[i])?.let { f(it, 0, i) }
            }
            is AgentMessage.Exit -> hashOf(m.value)?.let { f(it, 0, ROLE_RETURN) }
            is AgentMessage.Hook -> {
                for (i in m.values.indices) {
                    if (i > 254) break
                    hashOf(m.values[i])?.let { f(it, 1, i) }
                }
                f(m.objId.toInt(), 1, ROLE_THIS)
            }
            else -> {}
        }
    }

    /**
     * Indexa hasta el `seq` de traza [uptoSeq] (por defecto todo) y todos los ganchos grabados. Reanuda desde la marca
     * de agua de la sesión; cada lote va en su transacción con `INSERT OR IGNORE` (cancelar y reanudar no duplica).
     * true = completo hasta ahí; si además la sesión está cerrada y se indexó todo, `obj_index = 1`.
     */
    fun backfill(
        store: SessionStore, sessionId: Long, chunk: Int = 20_000, uptoSeq: Long = Long.MAX_VALUE,
        isCancelled: () -> Boolean, progress: (Float) -> Unit,
    ): Boolean {
        val info = store.sessions().firstOrNull { it.id == sessionId } ?: return false
        val total = (info.eventCount + info.hookCount).coerceAtLeast(1).toFloat()
        var done = 0L
        for (src in 0..1) {
            while (true) {
                if (isCancelled()) return false
                val finished = synchronized(store.indexLock(sessionId)) {
                    val (wEv, wHk, _) = store.indexState(sessionId) ?: return false
                    val after = if (src == 0) wEv else wHk
                    val n = if (src == 0) minOf(chunk.toLong(), uptoSeq - after).toInt() else chunk
                    if (n <= 0) return@synchronized true
                    val rows: List<Pair<Long, AgentMessage>> =
                        if (src == 0) store.events(sessionId, after, n).map { it.seq to it.message }
                        else store.hooks(sessionId, after, n).map { it.seq to it.hook }
                    if (rows.isEmpty()) return@synchronized true
                    store.insertRefs(sessionId, src, rows.last().first, rows)
                    done += rows.size
                    false
                }
                if (finished) break
                progress((done / total).coerceAtMost(1f))
            }
        }
        if (uptoSeq == Long.MAX_VALUE && store.indexState(sessionId)?.third == true) store.markObjIndexed(sessionId)
        progress(1f)
        return true
    }

    /** Espera/conduce el índice hasta [uptoSeq] en un hilo de E/S; cancelable. Los consumidores lo llaman antes de leer `obj_refs`. */
    suspend fun ensureIndexed(store: SessionStore, sessionId: Long, uptoSeq: Long) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            check(backfill(store, sessionId, 5_000, uptoSeq, { !isActive }, {})) { "no se pudo indexar la sesión $sessionId" }
        }
    }
}

/** Un hilo de baja prioridad que pone al día el índice de las sesiones que graban; coalesce avisos repetidos. */
internal class ObjectIndexer(private val store: SessionStore) {
    private val pending = java.util.Collections.synchronizedSet(HashSet<Long>())
    private val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "obj-indexer").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    fun kick(sessionId: Long) {
        if (!pending.add(sessionId)) return
        exec.execute {
            pending.remove(sessionId)  // un aviso durante la pasada programa otra
            // La base puede estar cerrada/borrada (sesión eliminada, fin de proceso): se abandona sin ruido.
            // Con la sesión abierta cede el candado de escritura al grabador (lotes pequeños + pausa); cerrada, a toda marcha.
            runCatching {
                ObjectIndex.backfill(store, sessionId, 1_000, Long.MAX_VALUE, { false }, {
                    if (store.indexState(sessionId)?.third == false) Thread.sleep(20)
                })
            }
        }
    }
}
