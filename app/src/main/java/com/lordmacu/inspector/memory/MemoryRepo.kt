package com.lordmacu.inspector.memory

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.flow.Flow

/**
 * Consultas de memoria con nombres reales: traduce real → ofuscado al pedir y ofuscado → real al mostrar, y guarda
 * lo visto en [store]. Nada corre en el hilo principal (el llamador usa su propio dispatcher).
 * Las clases se muestran como `com.x.Y` (con puntos), igual que [NameResolver.cls].
 */
class MemoryRepo(
    private val rpc: AgentRpc,
    private val store: MemoryPersistence,
    private val sessionId: Long,
    private val names: NameResolver,
    private val d: Deobfuscator?,
    private val now: () -> Long,
) {
    /** `com.x.Y`, `Lcom/x/Y;` o `[Lcom/x/Y;` (real) → descriptor ofuscado; sin mapping o sin entrada, tal cual. */
    private fun obfSig(real: String): String {
        val sig = if (real.startsWith("L") && real.endsWith(";") || real.startsWith("[")) real else "L" + real.replace('.', '/') + ";"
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
        fields = o.fields.map { HeapField(d?.realField(o.classSig, it.name) ?: it.name, realType(it.type), realValue(it.value)) },
    )

    private fun real(r: HeapRef) = r.copy(
        classSig = names.cls(r.classSig), via = if (r.kind == 0) d?.realField(r.classSig, r.via) ?: r.via else r.via,
    )

    private fun realRows(rows: List<HistoRow>) = rows.map { it.copy(classSig = names.cls(it.classSig)) }

    /** El extracto viene en el campo sintético "(texto)" o "(bytes)"; [AgentMessage.HeapObject.from] = dónde empieza. */
    private fun textHit(o: AgentMessage.HeapObject, refs: List<HeapRef>, pat: String, ignoreCase: Boolean): TextHit {
        val v = o.fields.firstOrNull { it.name == "(texto)" || it.name == "(bytes)" }?.value
        val (text, cutAfter) = when (v) {
            is WireValue.Str -> v.text to v.truncated
            is WireValue.Bytes -> String(v.data, Charsets.UTF_8) to (v.truncated || v.data.size < v.totalLen)
            else -> "" to false
        }
        val i = text.indexOf(pat, ignoreCase = ignoreCase).coerceAtLeast(0)
        return TextHit(text, i, (i + pat.length).coerceAtMost(text.length), o.from > 0, cutAfter, o, refs)
    }

    suspend fun histo(): HeapHisto {
        val h = rpc.heapHisto()
        val out = HeapHisto(0, now(), h.pauseNs, h.objects, h.bytes, realRows(h.rows))
        return out.copy(id = store.saveHisto(sessionId, out))
    }

    suspend fun find(realClass: String, max: Int, sub: Boolean, hash: Int? = null): FindResult<AgentMessage.HeapObject> {
        val r = rpc.heapFind(obfSig(realClass), max, sub, hash)
        return FindResult(r.objects.map { real(it) }, r.total, r.truncated, r.pauseNs)
    }

    suspend fun statics(realClass: String): List<AgentMessage.HeapObject> =
        rpc.classes(obfSig(realClass)).map { real(it) }
            .onEach { store.saveObject(sessionId, it) }

    suspend fun searchText(query: String, hex: Boolean, ignoreCase: Boolean, where: Set<TextTarget>, max: Int = 100): TextSearch {
        require(where.isNotEmpty()) { "Elige dónde buscar" }
        val r = rpc.textSearch(TextQuery.pattern(query, hex), where.sumOf { it.bit }, if (hex) 2 else if (ignoreCase) 1 else 0, max)
        val pat = String(TextQuery.pattern(query, hex), Charsets.UTF_8)
        val hits = r.hits.map { textHit(real(it.obj), it.refs.refs.map(::real), pat, ignoreCase) }
        val s = TextSearch(0, now(), query, hex, ignoreCase, where, r.pauseNs, r.total, r.truncated, hits)
        return s.copy(id = store.saveTextSearch(sessionId, s))
    }

    suspend fun open(handle: Long, index: Int?, from: Int = 0): AgentMessage.HeapObject =
        real(rpc.open(handle, index, from)).also { store.saveObject(sessionId, it) }

    suspend fun referrers(handle: Long): List<HeapRef> = rpc.referrers(handle).refs.map(::real)

    suspend fun alloc(seconds: Int, sampleEvery: Int, stop: Flow<Unit>): AllocRun {
        val start = now()
        val a = rpc.alloc(sampleEvery, seconds * 1000, stop)
        val sites = a.sites.map { s ->
            val frames = s.frames.flatMap { f ->
                d?.frames(f.cls, f.method, f.line)?.takeIf { it.isNotEmpty() }?.map { AllocFrame(it.className, it.method, it.line) } ?: listOf(f)
            }
            AllocSiteReal(names.cls(s.classSig), s.count, s.bytes, frames)
        }
        val run = AllocRun(0, start, a.sampleEvery, a.durationNs, a.totalCount, a.totalBytes, a.sampled, a.lost, realRows(a.classes), sites)
        return run.copy(id = store.saveAllocRun(sessionId, run))
    }
}
