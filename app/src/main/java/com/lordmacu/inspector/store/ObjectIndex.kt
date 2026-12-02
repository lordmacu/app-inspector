package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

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
     * Indexa una sesión vieja: cada lote en su transacción con `INSERT OR IGNORE` (reanudable sin duplicar).
     * true = completo y `obj_index = 1`; false = cancelado.
     */
    fun backfill(
        store: SessionStore, sessionId: Long, chunk: Int = 20_000, isCancelled: () -> Boolean, progress: (Float) -> Unit,
    ): Boolean {
        val info = store.sessions().firstOrNull { it.id == sessionId } ?: return false
        val total = (info.eventCount + info.hookCount).coerceAtLeast(1).toFloat()
        var done = 0L
        for (src in 0..1) {
            var after = 0L
            while (true) {
                if (isCancelled()) return false
                val rows: List<Pair<Long, AgentMessage>> =
                    if (src == 0) store.events(sessionId, after, chunk).map { it.seq to it.message }
                    else store.hooks(sessionId, after, chunk).map { it.seq to it.hook }
                if (rows.isEmpty()) break
                store.insertRefs(sessionId, rows)
                after = rows.last().first
                done += rows.size
                progress((done / total).coerceAtMost(1f))
            }
        }
        store.markObjIndexed(sessionId)
        progress(1f)
        return true
    }
}
