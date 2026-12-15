package com.lordmacu.inspector.memory

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.service.RpcResult
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Consultas de memoria con nombres reales: traduce real → ofuscado al pedir y ofuscado → real al devolver. Lo que
 * recibe [store] va CRUDO (tal como llegó del agente; se traduce al mostrar, como el resto de la base). Las llamadas
 * a [store] corren en [io], así que se puede llamar desde el hilo principal. Las clases se devuelven como `com.x.Y`.
 */
class MemoryRepo(
    private val rpc: AgentRpc,
    private val store: MemoryPersistence,
    private val sessionId: Long,
    private val names: NameResolver,
    private val d: Deobfuscator?,
    private val now: () -> Long,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    /**
     * Real (`com.x.Y`, `Lcom/x/Y;`, `[Lcom.x.Y`, `[Lcom/x/Y;`, `[I`…) → descriptor ofuscado; sin mapping o sin entrada,
     * el descriptor normalizado. [NameResolver.cls] devuelve los arreglos como `[Lcom.x.Y`, de ahí la normalización.
     */
    private fun obfSig(real: String): String {
        val dims = real.takeWhile { it == '[' }
        val rest = real.substring(dims.length)
        val elem = when {
            dims.isNotEmpty() && rest.length == 1 && rest[0] in "ZBCSIJFD" -> rest
            // Descriptor solo si es arreglo o termina en ";": `Logger` (paquete por defecto) es una clase, no `L` + `ogger`.
            rest.startsWith("L") && (dims.isNotEmpty() || rest.endsWith(";")) -> "L" + rest.drop(1).removeSuffix(";").replace('.', '/') + ";"
            else -> "L" + rest.replace('.', '/') + ";"
        }
        val sig = dims + elem
        return d?.obfClass(sig) ?: sig
    }

    private fun realType(sig: String) = if (sig.startsWith("L") || sig.startsWith("[")) names.cls(sig) else sig

    private fun realValue(v: WireValue): WireValue = when (v) {
        is WireValue.Obj -> v.copy(classSig = names.cls(v.classSig))
        is WireValue.Arr -> v.copy(classSig = names.cls(v.classSig))
        else -> v
    }

    /** Mismo objeto con clase, campos y tipos reales ([AgentMessage.HeapObject] sigue siendo el modelo). */
    private fun real(o: AgentMessage.HeapObject) = o.copy(
        classSig = names.cls(o.classSig),
        fields = o.fields.map { HeapField(d?.realField(it.owner ?: o.classSig, it.name) ?: it.name, realType(it.type), realValue(it.value), it.owner?.let(names::cls)) },
    )

    private fun real(r: HeapRef) = r.copy(
        classSig = names.cls(r.classSig), via = if (r.kind == 0) d?.realField(r.classSig, r.via) ?: r.via else r.via,
    )

    private fun realRows(rows: List<HistoRow>) = rows.map { it.copy(classSig = names.cls(it.classSig)) }

    private fun realFrame(f: AllocFrame): List<AllocFrame> =
        // Sin línea (release) el marco trae el pc dex: se retraza por pc (solo entradas con rango).
        (if (f.line <= 0 && f.pc >= 0) d?.frames(f.cls, f.method, f.pc, rangedOnly = true) else d?.frames(f.cls, f.method, f.line))?.takeIf { it.isNotEmpty() }?.map { AllocFrame(it.className, it.method, it.line) } ?: listOf(f)

    /**
     * El extracto viene en el campo sintético "(texto)" o "(bytes)". "(posición)" es dónde está la coincidencia en el texto
     * entero (unidades UTF-16 en String/char[], bytes en byte[]), "(codificación)" cuál coincidió y "(largo)" cuánto mide
     * (mismas unidades) y [AgentMessage.HeapObject.from] dónde empieza el extracto. En String sin "(posición)" se busca el
     * patrón; en byte[] sin ella no se marca nada (start = end = 0).
     */
    private fun textHit(o: AgentMessage.HeapObject, refs: List<HeapRef>, pat: ByteArray, ignoreCase: Boolean, partial: Boolean = false): TextHit {
        val v = o.fields.firstOrNull { it.name == "(texto)" || it.name == "(bytes)" }?.value
        val pos = (o.fields.firstOrNull { it.name == "(posición)" }?.value as? WireValue.IntV)?.v
        val enc = (o.fields.firstOrNull { it.name == "(codificación)" }?.value as? WireValue.Str)?.text
        val largo = (o.fields.firstOrNull { it.name == "(largo)" }?.value as? WireValue.IntV)?.v
        val text: String
        val cutAfter: Boolean
        var start: Int
        var len: Int
        if (v is WireValue.Bytes) {
            cutAfter = v.truncated || v.data.size < v.totalLen
            val rel = (pos ?: -1) - o.from  // byte de la coincidencia dentro del extracto
            val d = v.data
            if (enc == "utf16le" || enc == "utf16be") {
                // UTF-16 en bytes: se decodifica desde el primer byte alineado con la coincidencia
                val cs = if (enc == "utf16le") Charsets.UTF_16LE else Charsets.UTF_16BE
                val skip = if (rel >= 0) rel % 2 else 0
                text = String(d, skip, d.size - skip, cs)
                start = if (rel >= 0) (rel - skip) / 2 else -1
                len = (largo ?: pat.size) / 2
            } else {
                text = String(d, Charsets.UTF_8)
                start = if (rel in 0..d.size) String(d, 0, rel, Charsets.UTF_8).length else -1
                val n = largo ?: pat.size
                len = if (rel in 0..d.size) String(d, rel, minOf(n, d.size - rel), Charsets.UTF_8).length else 0
            }
        } else {
            text = (v as? WireValue.Str)?.text ?: ""
            cutAfter = (v as? WireValue.Str)?.truncated ?: false
            len = largo ?: String(pat, Charsets.UTF_8).length
            start = if (pos != null) pos - o.from else text.indexOf(String(pat, Charsets.UTF_8), ignoreCase = ignoreCase)
        }
        if (start !in 0..text.length) start = -1
        val s = start.coerceAtLeast(0)
        val e = if (start < 0) 0 else (s + len).coerceAtMost(text.length)
        return TextHit(text, s, e, o.from > 0, cutAfter, o, refs, partial)
    }

    private suspend fun <T> persist(f: () -> T): T = withContext(io) { f() }

    suspend fun modules() = rpc.modules()

    suspend fun nativeRead(addr: Long, len: Int) = rpc.nativeRead(addr, len)

    suspend fun nativeFind(pattern: ByteArray, module: String?, max: Int, from: Long = 0, to: Long = 0, after: Long = 0) = rpc.nativeFind(pattern, module, max, from, to, after)
    suspend fun nativeHookSet(module: String, loc: String, maxHits: Int, dump: String, hw: Boolean = false, all: Boolean = false) = rpc.nativeHookSet(module, loc, maxHits, dump, hw, all)
    suspend fun nativeHookClear(id: Int) = rpc.nativeHookClear(id)
    suspend fun nativeHookList() = rpc.nativeHookList()
    suspend fun dexScan(max: Int, all: Boolean, from: Long, to: Long) = rpc.dexScan(max, all, from, to)
    suspend fun classDump(classSig: String, listing: Boolean = false) = rpc.classDump(classSig, listing)
    suspend fun classes(mode: Int, query: String, inApp: Boolean, from: Int, limit: Int) = rpc.classes(mode, query, inApp, from, limit)

    suspend fun histo(top: Int = 300): HeapHisto {
        val h = rpc.heapHisto(top)
        val raw = HeapHisto(0, now(), h.pauseNs, h.objects, h.bytes, h.rows)
        val id = persist { store.saveHisto(sessionId, raw) }
        return raw.copy(id = id, rows = realRows(raw.rows))
    }

    suspend fun find(realClass: String, max: Int, sub: Boolean, hash: Int? = null): FindResult<AgentMessage.HeapObject> {
        val r = rpc.heapFind(obfSig(realClass), max, sub, hash)
        return FindResult(r.objects.map { real(it) }, r.total, r.truncated, r.pauseNs)
    }

    /** Vistas de estáticos de las clases con ese nombre (varias con más de un classloader); [FindResult.total] = cuántas. */
    suspend fun statics(realClass: String): FindResult<AgentMessage.HeapObject> {
        val r = rpc.classes(obfSig(realClass))
        persist { r.value.forEach { store.saveObject(sessionId, it) } }
        return FindResult(r.value.map { real(it) }, r.total ?: r.value.size.toLong(), r.truncated, r.pauseNs)
    }

    suspend fun searchText(query: String, hex: Boolean, ignoreCase: Boolean, where: Set<TextTarget>, max: Int = 100, after: Int = 0): TextSearch {
        require(where.isNotEmpty()) { "Elige dónde buscar" }
        val pat = TextQuery.pattern(query, hex)
        val r = rpc.textSearch(pat, where.sumOf { it.bit }, if (hex) 2 else if (ignoreCase) 1 else 0, max, after)
        val hits = r.hits.map { textHit(it.obj, it.refs.refs, pat, ignoreCase, it.refs.status == 5) }
        val raw = TextSearch(0, now(), query, hex, ignoreCase, where, r.pauseNs, r.total, r.truncated, hits, r.scannedTo)
        val id = persist { store.saveTextSearch(sessionId, raw) }
        return raw.copy(id = id, hits = hits.map { it.copy(obj = real(it.obj), retainers = it.retainers.map(::real)) })
    }

    suspend fun open(handle: Long, index: Int?, from: Int = 0): RpcResult<AgentMessage.HeapObject> {
        val r = rpc.open(handle, index, from)
        persist { store.saveObject(sessionId, r.value) }
        return r.copy(value = real(r.value))
    }

    suspend fun pin(mode: Int, handle: Long): Int = rpc.pin(mode, handle)
    suspend fun readHandle(handle: Long, offset: Long, len: Int) = rpc.readHandle(handle, offset, len)

    suspend fun referrers(handle: Long): RpcResult<List<HeapRef>> {
        val r = rpc.referrers(handle)
        return RpcResult(r.value.refs.map(::real), r.truncated, r.pauseNs)
    }

    suspend fun alloc(seconds: Int, sampleEvery: Int, stop: Flow<Unit>): AllocRun {
        val start = now()
        val a = rpc.alloc(sampleEvery, seconds * 1000, stop)
        val raw = AllocRun(
            0, start, a.sampleEvery, a.durationNs, a.totalCount, a.totalBytes, a.sampled, a.lost, a.classes,
            a.sites.map { AllocSiteReal(it.classSig, it.count, it.bytes, it.frames) },
        )
        val id = persist { store.saveAllocRun(sessionId, raw) }
        return raw.copy(
            id = id, classes = realRows(raw.classes),
            sites = raw.sites.map { it.copy(classSig = names.cls(it.classSig), frames = it.frames.flatMap(::realFrame)) },
        )
    }
}
