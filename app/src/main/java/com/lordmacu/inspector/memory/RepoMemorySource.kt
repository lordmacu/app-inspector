package com.lordmacu.inspector.memory

import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.bubble.HeapObj
import com.lordmacu.inspector.ui.bubble.MemReply
import com.lordmacu.inspector.ui.bubble.MemoryLimits
import com.lordmacu.inspector.ui.bubble.MemorySource
import com.lordmacu.inspector.ui.bubble.MemorySourceException
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.ui.bubble.TextOptions
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import kotlinx.coroutines.CancellationException

/**
 * [MemorySource] de la burbuja sobre [MemoryRepo]. Los fallos del agente salen como [MemorySourceException] con su
 * status; los pedidos mal armados (hex inválido, consulta vacía) como status 6 con el mensaje en español.
 * El status 5 (truncado) nunca es excepción: llega como [MemReply.truncated] con lo recibido.
 */
class RepoMemorySource(private val repo: MemoryRepo, private val rpc: AgentRpc) : MemorySource {
    override val caps: Int get() = rpc.caps

    private suspend fun <T> guard(f: suspend () -> T): T =
        try { f() } catch (e: CancellationException) { throw e }
        catch (e: MemoryException) { throw MemorySourceException(e.status, e.message) }
        catch (e: IllegalArgumentException) { throw MemorySourceException(6, e.message) }

    override suspend fun histogram(): MemReply<List<HistoRow>> = guard {
        val h = repo.histo(MemoryLimits.HISTO_TOP)  // todas las clases que quepan: una clase pequeña (3 instancias) no debe quedar fuera
        MemReply(h.rows, false, h.pauseNs, null)
    }

    override suspend fun instances(classSig: String, max: Int): MemReply<List<HeapObj>> = guard {
        val r = repo.find(classSig, max, false)
        MemReply(r.objects, r.truncated, r.pauseNs, r.total)
    }

    override suspend fun open(handle: Long, from: Int, max: Int): MemReply<HeapObj> = guard {
        val r = repo.open(handle, null, from)
        MemReply(r.value, r.truncated, r.pauseNs)
    }

    /** Abre el campo/elemento [index] de [handle] (null = el propio objeto); [from] pagina. */
    suspend fun openField(handle: Long, index: Int?, from: Int = 0): MemReply<HeapObj> = guard {
        val r = repo.open(handle, index, from)
        MemReply(r.value, r.truncated, r.pauseNs)
    }

    /** El objeto vivo con ese hash de identidad (null si ya no está). */
    suspend fun byHash(realClass: String, hash: Int): MemReply<HeapObj?> = guard {
        val r = repo.find(realClass, 1, false, hash)
        MemReply(r.objects.firstOrNull(), false, r.pauseNs)
    }

    /** Prefiere la vista de una clase inicializada (estado bit 4); con varias copias avisa ([MemReply.truncated], total = cuántas). */
    override suspend fun statics(classSig: String): MemReply<HeapObj> = guard {
        val r = repo.statics(classSig)
        val v = r.objects.firstOrNull { it.size and 4L != 0L } ?: r.objects.firstOrNull()
            ?: throw MemorySourceException(6, "La clase no está cargada en la app")
        MemReply(v, r.truncated || r.objects.size > 1, r.pauseNs, r.objects.size.toLong())
    }

    override suspend fun referrers(handle: Long): MemReply<List<HeapRef>> = guard {
        val r = repo.referrers(handle)
        MemReply(r.value, r.truncated, r.pauseNs)
    }

    override suspend fun findText(q: TextOptions, max: Int): MemReply<List<TextHit>> = guard {
        val where = buildSet {
            if (q.inString) add(TextTarget.STRING)
            if (q.inChars) add(TextTarget.CHARS)
            if (q.inBytes) add(TextTarget.BYTES)
        }
        val s = repo.searchText(q.pattern, q.hex, q.ignoreCase, where, max)
        MemReply(s.hits, s.truncated, s.pauseNs, s.total)
    }
}
