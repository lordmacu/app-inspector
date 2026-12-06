package com.lordmacu.inspector.capture

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.store.CaptureStore
import com.lordmacu.inspector.store.RawCapture
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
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
data class Capture(val row: CaptureRow, val copies: List<ObjCopy>, /** Llamadores `Clase.método(firma):línea` de la copia `stack`; null = sin pila. */ val stack: List<String>? = null)

/**
 * Lee las capturas de una sesión (bloqueante: llamar fuera del hilo principal). Lo guardado va CRUDO; aquí se traduce a los nombres
 * reales al devolver. [d] traduce además los nombres de campo (contra la clase en tiempo de ejecución, como MemoryRepo).
 */
class CaptureRepo(private val store: SessionStore, private val sessionId: Long, private val names: NameResolver, private val d: Deobfuscator? = null) {
    private val db = CaptureStore(store)

    fun list(method: String? = null, afterId: Long = 0, limit: Int = 50, names: List<String> = emptyList(), exact: Boolean = false): List<CaptureRow> =
        db.list(sessionId, listOfNotNull(method) + names, afterId, limit, exact).map(::row)

    /**
     * Operaciones crypto agrupadas ([CaptureOps.group]) sobre hasta [SCAN] capturas con id > [afterId]. Si salen más de [limit] operaciones,
     * se corta en el arranque de la primera sobrante (sus pasos posteriores salen `open`; el resto llega en la página siguiente como `partial`).
     */
    fun ops(names: List<String> = emptyList(), afterId: Long = 0, limit: Int = 20): CaptureOps.Result {
        // CaptureStore.list topa en MAX_PAGE: se pagina hasta SCAN para que `truncated` pueda ser cierto
        val rows = ArrayList<RawCapture>()
        var after = afterId
        while (rows.size < SCAN) {
            val want = minOf(CaptureStore.MAX_PAGE, SCAN - rows.size)
            val page = db.list(sessionId, names, after, want)
            rows += page
            if (page.size < want) break
            after = page.last().id
        }
        val caps = rows.mapNotNull { get(it.id) }
        // estado de cada instancia en el borde: las filas justo antes de la página (el mismo filtro de nombres) dicen cuáles ya cerraron su digest
        val closedBefore = if (afterId <= 0) emptySet() else {
            val back = db.list(sessionId, names, maxOf(0, afterId - CaptureStore.MAX_PAGE), CaptureStore.MAX_PAGE).filter { it.id <= afterId }
            CaptureOps.group(back.mapNotNull { get(it.id) }).closed
        }
        val all = CaptureOps.group(caps, afterId > 0, closedBefore)
        if (all.ops.size <= limit) return CaptureOps.Result(all.ops, all.orphans, caps.lastOrNull()?.row?.id ?: afterId, rows.size >= SCAN)
        val cut = all.ops[limit].id
        val part = CaptureOps.group(caps.filter { it.row.id < cut }, afterId > 0, closedBefore)
        return CaptureOps.Result(part.ops, part.orphans, cut - 1, true)
    }

    /** Capturas del CALL observado [callId] (filtro en SQL antes del límite), ascendentes desde [afterId]. */
    fun listByCall(callId: Int, afterId: Long = 0, limit: Int = 200): List<CaptureRow> = db.listByCall(sessionId, callId, afterId, limit).map(::row)

    /**
     * Firmas con que se grabaron los ganchos [names] (para recomputar el hash legacy `_<6hex>`): las capturas de predicado (`capp.`)
     * hashearon el descriptor CRUDO del agente, así que van crudas y reales; las puntuales (`cap.`) hashearon el real: solo el real
     * (un crudo daría falsos candidatos de otro método). Solo consulta esos nombres.
     */
    fun recordedSigs(names: Collection<String>): Map<String, Set<String>> = db.sigsByHook(sessionId, names).mapValues { (n, v) ->
        if (n.startsWith(CaptureConfig.PREDICATE_PREFIX)) v + v.map(::realSig) else v.map(::realSig).toSet()
    }

    /** Nombres de los ganchos de captura REALMENTE instalados en esta sesión (HOOK_DEF), no los que daría la config de hoy. */
    fun installedHookNames(): List<String> = store.hookDefs(sessionId).values.filter { it.category == CaptureStore.CATEGORY }.map { it.name }

    /** Las más nuevas primero (hasta [limit], máx. 200), de un gancho ([hook] = nombre `cap.Clase.método`) o de todos. */
    fun latest(hook: String? = null, limit: Int = 200): List<CaptureRow> = db.latest(sessionId, hook, limit).map(::row)

    fun get(id: Long): Capture? = db.get(sessionId, id)?.let { r ->
        val (stack, rest) = CaptureStack.split(CaptureStore.unpack(r.copies).mapNotNull { try { CopyCodec.decode(it) } catch (_: ProtocolException) { null } }, names)
        Capture(row(r), rest.map(::real), stack)
    }

    /**
     * Sin distinguir mayúsculas (la consulta se recorta a [CaptureStore.MAX_QUERY] caracteres). Más nuevas primero, hasta [limit] (máx. 200);
     * la página siguiente = [beforeId] con el id de la última fila. Los nombres de clase se buscan por su nombre real, pero el de las
     * capturas YA guardadas es el que daba el mapping al grabar: si luego llega el mapping, usa [reindex].
     */
    fun search(text: String, limit: Int = 200, beforeId: Long = Long.MAX_VALUE, names: List<String> = emptyList(), exact: Boolean = false): List<CaptureRow> =
        db.search(sessionId, text.trim().lowercase(), limit, beforeId, names, exact).map(::row)

    /** Omitidas y recortadas acumuladas por gancho de captura (nombre del gancho -> contadores), también de sesiones ya cerradas. */
    fun hookCounts() = db.hookCounts(sessionId)

    /** Vuelve a indexar texto y resúmenes con los nombres de ahora (bloqueante, transacciones pequeñas, para si [active] es false). */
    fun reindex(active: () -> Boolean = { true }): Int = db.reindex(sessionId, names, active)

    private companion object { const val SCAN = 500 }

    private fun row(r: RawCapture) = CaptureRow(r.id, r.ts, r.tid, r.name, realSig(r.sig), r.phase, r.omitted, r.truncated, r.flags, r.summary)

    /** Descriptor de método con las clases reales (`(Lcom/x/Y;I)V` con los nombres de R8 traducidos). */
    private fun realSig(sig: String): String = com.lordmacu.inspector.ui.bubble.realDescriptor(sig, names)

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
            CopyNode(cls(n.classSig), n.hash, n.arrayLen, n.fields.map { f -> CopyField(d?.realField(f.owner ?: n.classSig, f.name) ?: f.name, cls(f.type), f.child, realValue(f.value)) })
        },
    )
}
