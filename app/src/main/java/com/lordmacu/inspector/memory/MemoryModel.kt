package com.lordmacu.inspector.memory

import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue

/** Fallo de una consulta de memoria; [status] sigue a REPLY_STATUS (0 no es error; 2 también = "relanza la app"). El mensaje va en español. */
class MemoryException(val status: Int, msg: String) : Exception(msg)

/** Histograma con nombres reales. [id] 0 = aún no guardado. */
data class HeapHisto(val id: Long, val takenAt: Long, val pauseNs: Long, val objects: Long, val bytes: Long, val rows: List<HistoRow>)
data class HeapHistoInfo(val id: Long, val takenAt: Long, val pauseNs: Long, val objects: Long, val bytes: Long)

/** [T] = HeapObject (nombres crudos, de [AgentRpc]) o con nombres reales (de [MemoryRepo]). */
data class FindResult<T>(val objects: List<T>, val total: Long, val truncated: Boolean, val pauseNs: Long)

enum class TextTarget(val bit: Int) { STRING(1), CHARS(2), BYTES(4) }

data class TextSearch(
    val id: Long, val takenAt: Long, val query: String, val hex: Boolean, val ignoreCase: Boolean, val where: Set<TextTarget>,
    val pauseNs: Long, val total: Long, val truncated: Boolean, val hits: List<TextHit>,
    /** Objetos del heap ya recorridos cuando [truncated] (0 = el agente no lo dio); la búsqueda sigue con `after = scannedTo`. No se persiste. */
    val scannedTo: Long = 0,
)

data class AllocSiteReal(val classSig: String, val count: Long, val bytes: Long, val frames: List<AllocFrame>)
data class AllocRun(
    val id: Long, val startedAt: Long, val sampleEvery: Int, val durationNs: Long, val totalCount: Long, val totalBytes: Long,
    val sampled: Long, val lost: Long, val classes: List<HistoRow>, val sites: List<AllocSiteReal>,
)

/** Lo que [MemoryRepo] guarda de lo visto; 7b lo implementa sobre SessionStore (schema v6). Devuelven el id asignado. */
interface MemoryPersistence {
    fun saveHisto(sessionId: Long, h: HeapHisto): Long
    fun saveObject(sessionId: Long, o: AgentMessage.HeapObject): Long
    fun saveTextSearch(sessionId: Long, s: TextSearch): Long
    fun saveAllocRun(sessionId: Long, r: AllocRun): Long
}
