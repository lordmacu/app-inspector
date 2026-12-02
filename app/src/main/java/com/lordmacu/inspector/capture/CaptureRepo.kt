package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.store.CaptureStore
import com.lordmacu.inspector.store.RawCapture
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.CaptureEntry
import com.lordmacu.inspector.ui.bubble.captureSummary
import com.lordmacu.inspector.wire.CopyCodec
import com.lordmacu.inspector.wire.CopyField
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.ProtocolException
import com.lordmacu.inspector.wire.WireValue

data class CaptureRow(
    val id: Long, val ts: Long, val tid: Int, val name: String, val sig: String, val phase: Int,
    val omitted: Int, val truncated: Int, val flags: Int, val summary: String,
)

/** Una captura con sus copias decodificadas y los nombres de clase reales. */
data class Capture(val row: CaptureRow, val copies: List<ObjCopy>)

/**
 * Lee las capturas de una sesión (bloqueante: llamar fuera del hilo principal). Lo guardado va CRUDO; aquí se traduce a los nombres
 * reales al devolver. [d] no se usa para nada más que [names] (se deja por simetría con MemoryRepo).
 */
class CaptureRepo(store: SessionStore, private val sessionId: Long, private val names: NameResolver, d: Deobfuscator? = null) {
    private val db = CaptureStore(store)

    fun list(method: String? = null, afterId: Long = 0, limit: Int = 50): List<CaptureRow> =
        db.list(sessionId, method, afterId, limit).map(::row)

    fun get(id: Long): Capture? = db.get(sessionId, id)?.let { Capture(row(it), copies(it).map(::real)) }

    /** Sin distinguir mayúsculas; los nombres de clase se buscan por su nombre real (así se indexaron). Máximo [limit] filas. */
    fun search(text: String, limit: Int = 200): List<CaptureRow> =
        db.search(sessionId, text.trim().lowercase(), limit).map(::row)

    private fun copies(r: RawCapture): List<ObjCopy> =
        CaptureStore.unpack(r.copies).mapNotNull { try { CopyCodec.decode(it) } catch (_: ProtocolException) { null } }

    private fun row(r: RawCapture): CaptureRow {
        val first = copies(r).firstOrNull()
        val summary = if (first == null) "(copia ilegible)" else captureSummary(CaptureEntry(r.ts, r.phase == 1, r.name, first, r.omitted.toLong(), 0), names)
        return CaptureRow(r.id, r.ts, r.tid, r.name, realSig(r.sig), r.phase, r.omitted, r.truncated, r.flags, summary)
    }

    /** Descriptor de método con las clases reales (`(Lcom/x/Y;I)V` con los nombres de R8 traducidos). */
    private fun realSig(sig: String): String =
        Regex("L([^;]+);").replace(sig) { m -> "L" + names.cls(m.value).replace('.', '/') + ";" }

    private fun realValue(v: WireValue): WireValue = when (v) {
        is WireValue.Obj -> v.copy(classSig = cls(v.classSig))
        is WireValue.Arr -> v.copy(classSig = cls(v.classSig))
        is WireValue.Boxed -> v.copy(classSig = cls(v.classSig))
        else -> v
    }

    private fun cls(sig: String) = if (sig.startsWith("L") || sig.startsWith("[")) names.cls(sig) else sig

    private fun real(c: ObjCopy) = c.copy(
        root = realValue(c.root),
        nodes = c.nodes.map { n ->
            CopyNode(cls(n.classSig), n.hash, n.arrayLen, n.fields.map { f -> CopyField(f.name, cls(f.type), f.child, realValue(f.value)) })
        },
    )
}
