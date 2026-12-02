package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.ensureActive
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
                val o = m.objId.toInt()
                if (o != 0) f(o, 1, ROLE_THIS)  // objId 0 = sin objeto: no se indexa (ruido masivo)
            }
            else -> {}
        }
    }

    /**
     * Indexa hasta el `seq` de traza [uptoSeq] (por defecto todo lo grabado) y los ganchos grabados al empezar (tope
     * `MAX(seq)` leído al inicio: no persigue a un grabador rápido; un nuevo aviso al indexador cubre el resto).
     * Reanuda desde la marca de agua de la sesión; cada lote va en su transacción con `INSERT OR IGNORE` (cancelar y
     * reanudar no duplica). true = al día hasta ahí (un [uptoSeq] mayor que lo grabado se recorta a lo grabado);
     * false = cancelado o sesión inexistente. Al terminar marca `obj_index = 1` si la sesión está cerrada y completa
     * (un solo UPDATE condicional, sin carreras con el cierre).
     */
    fun backfill(
        store: SessionStore, sessionId: Long, chunk: Int = 20_000, uptoSeq: Long = Long.MAX_VALUE,
        isCancelled: () -> Boolean, progress: (Float) -> Unit,
    ): Boolean {
        val info = store.sessions().firstOrNull { it.id == sessionId } ?: return false
        val total = (info.eventCount + info.hookCount).coerceAtLeast(1).toFloat()
        val hookLimit = store.maxSeq(sessionId, "hooks")
        var done = 0L
        for (src in 0..1) {
            while (true) {
                if (isCancelled()) return false
                val finished = synchronized(store.indexLock(sessionId)) {
                    val (wEv, wHk, _) = store.indexState(sessionId) ?: return false
                    val after = if (src == 0) wEv else wHk
                    val n = if (src == 0) minOf(chunk.toLong(), uptoSeq - after).toInt() else chunk
                    if (n <= 0 || (src == 1 && after >= hookLimit)) return@synchronized true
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
        store.markObjIndexedIfComplete(sessionId)
        progress(1f)
        return true
    }

    /**
     * Pone al día el índice hasta [uptoSeq] (recortado a lo grabado) en un hilo de E/S; cancelable (lanza
     * `CancellationException`). Lanza [SessionDeletedException] si la sesión no existe o se borra a mitad. Los
     * consumidores lo llaman antes de leer `obj_refs` con un `seq` que ya vieron.
     */
    suspend fun ensureIndexed(store: SessionStore, sessionId: Long, uptoSeq: Long, progress: (Float) -> Unit = {}) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                if (!backfill(store, sessionId, 5_000, uptoSeq, { !isActive }, progress)) {
                    ensureActive()
                    throw SessionDeletedException(sessionId)
                }
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                // La sesión se borró entre una lectura y la escritura del lote (FK).
                if (store.indexState(sessionId) == null) throw SessionDeletedException(sessionId) else throw e
            }
        }
    }
}

class SessionDeletedException(val sessionId: Long) : RuntimeException("la sesión $sessionId ya no existe")

/**
 * Un hilo (daemon) que pone al día el índice de las sesiones que graban; coalesce avisos repetidos.
 * Ritmo con la sesión ABIERTA: lotes de 1 000 eventos y pausa de 20 ms, es decir < ~50 k ev/s; si el grabador supera
 * eso el rezago crece y se paga al cerrar (cerrada va a toda marcha) o en `ensureIndexed`. La prioridad del hilo solo
 * tiene efecto en Android; en la JVM de CI se ignora.
 */
internal class ObjectIndexer(private val store: SessionStore) {
    private val pending = java.util.Collections.synchronizedSet(HashSet<Long>())
    private val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "obj-indexer").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    fun kick(sessionId: Long) {
        if (!pending.add(sessionId)) return
        try {
            exec.execute {
                pending.remove(sessionId)  // un aviso durante la pasada programa otra
                // La base puede estar cerrada/borrada (sesión eliminada, fin de proceso): se abandona sin ruido.
                runCatching {
                    ObjectIndex.backfill(store, sessionId, 1_000, Long.MAX_VALUE, { exec.isShutdown }, {
                        if (store.indexState(sessionId)?.third == false) Thread.sleep(20)
                    })
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            pending.remove(sessionId)  // store cerrado
        }
    }

    /** Detiene el hilo y espera a que suelte la base (SessionStore.close). */
    fun shutdown() {
        exec.shutdownNow()
        exec.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
    }
}
