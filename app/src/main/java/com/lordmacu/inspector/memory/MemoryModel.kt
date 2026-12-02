package com.lordmacu.inspector.memory

import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue

/** Fallo de una consulta de memoria; [status] sigue a REPLY_STATUS (0 no es error; 2 también = "relanzá la app"). El mensaje va en español. */
class MemoryException(val status: Int, msg: String) : Exception(msg)

/** Histograma con nombres reales. [id] 0 = aún no guardado. */
data class HeapHisto(val id: Long, val takenAt: Long, val pauseNs: Long, val objects: Long, val bytes: Long, val rows: List<HistoRow>)
data class HeapHistoInfo(val id: Long, val takenAt: Long, val pauseNs: Long, val objects: Long, val bytes: Long)

/** Una clase que creció (o apareció) entre dos histogramas; [dBytes] negativo si se encogió o desapareció. */
data class Growth(val classSig: String, val dCount: Long, val dBytes: Long, val isNew: Boolean)

data class HeapObjField(val name: String, val type: String, val value: WireValue)

/** Objeto visto, con nombres reales. [kind] 0 objeto, 1 vista de estáticos (entonces [size] = estado de la clase). */
data class HeapObj(
    val handle: Long, val classSig: String, val hash: Int, val size: Long, val arrayLen: Int?, val from: Int,
    val fields: List<HeapObjField>, val kind: Int = 0, val seenAt: Long = 0,
)

/** [T] = HeapObject (crudo, de [AgentRpc]) o [HeapObj] (real, de [MemoryRepo]). */
data class FindResult<T>(val objects: List<T>, val total: Long, val truncated: Boolean, val pauseNs: Long)

/** [kind] como en HeapRef: 0 campo de objeto, 1 raíz JNI global, 2 clase del sistema, 3 hilo, 4 local de pila, 5 monitor, 6 otra. */
data class Referrer(val kind: Int, val handle: Long, val classSig: String, val hash: Int, val via: String)

enum class TextTarget(val bit: Int) { STRING(1), CHARS(2), BYTES(4) }

data class TextHit(val obj: HeapObj, val retainers: List<Referrer>)
data class TextSearch(
    val id: Long, val takenAt: Long, val query: String, val hex: Boolean, val ignoreCase: Boolean, val where: Set<TextTarget>,
    val pauseNs: Long, val total: Long, val truncated: Boolean, val hits: List<TextHit>,
)

data class AllocSiteReal(val classSig: String, val count: Long, val bytes: Long, val frames: List<AllocFrame>)
data class AllocRun(
    val id: Long, val startedAt: Long, val sampleEvery: Int, val durationNs: Long, val totalCount: Long, val totalBytes: Long,
    val sampled: Long, val lost: Long, val classes: List<HistoRow>, val sites: List<AllocSiteReal>,
)

/** Lo que [MemoryRepo] guarda de lo visto; 7b lo implementa sobre SessionStore (schema v6). Devuelven el id asignado. */
interface MemoryPersistence {
    fun saveHisto(sessionId: Long, h: HeapHisto): Long
    fun saveObject(sessionId: Long, o: HeapObj): Long
    fun saveTextSearch(sessionId: Long, s: TextSearch): Long
    fun saveAllocRun(sessionId: Long, r: AllocRun): Long
}
