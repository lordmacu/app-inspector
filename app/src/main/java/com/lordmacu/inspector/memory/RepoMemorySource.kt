package com.lordmacu.inspector.memory

import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.bubble.HeapObj
import com.lordmacu.inspector.ui.bubble.MemReply
import com.lordmacu.inspector.ui.bubble.MemorySource
import com.lordmacu.inspector.ui.bubble.MemorySourceException
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.ui.bubble.TextOptions
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow

/** [MemorySource] de la burbuja sobre [MemoryRepo]: los fallos del agente salen como [MemorySourceException]. */
class RepoMemorySource(private val repo: MemoryRepo, private val rpc: AgentRpc) : MemorySource {
    override val caps: Int get() = rpc.caps

    private suspend fun <T> guard(f: suspend () -> T): T =
        try { f() } catch (e: MemoryException) { throw MemorySourceException(e.status, e.message) }

    override suspend fun histogram(): MemReply<List<HistoRow>> = guard {
        val h = repo.histo()
        MemReply(h.rows, false, h.pauseNs, h.objects)
    }

    override suspend fun instances(classSig: String, max: Int): MemReply<List<HeapObj>> = guard {
        val r = repo.find(classSig, max, false)
        MemReply(r.objects, r.truncated, r.pauseNs, r.total)
    }

    override suspend fun open(handle: Long, from: Int, max: Int): MemReply<HeapObj> = guard { MemReply(repo.open(handle, null, from)) }

    override suspend fun statics(classSig: String): MemReply<HeapObj> = guard {
        MemReply(repo.statics(classSig).firstOrNull() ?: throw MemorySourceException(3, "Clase no cargada"))
    }

    override suspend fun referrers(handle: Long): MemReply<List<HeapRef>> = guard { MemReply(repo.referrers(handle)) }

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
