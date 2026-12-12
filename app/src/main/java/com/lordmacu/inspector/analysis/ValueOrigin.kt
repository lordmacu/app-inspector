package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.store.AnalysisSchema
import com.lordmacu.inspector.store.CaptureStore
import com.lordmacu.inspector.store.ObjectQueries
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage

/** src: 0 traza, 1 gancho, 2 red, 3 captura. Para src 3, `seq` = `captures.id` y `role` = 255 si la ruta es `ret.*`, 256 si `this.*`, N si `argN.*`. */
data class ValueHit(val ts: Long, val src: Int, val seq: Long, val role: Int, val tid: Int, val label: String, val value: String,
    /** Coincidencia sin verificar (red: solo prefijo FTS): entra al recorrido pero nunca es primera aparición ni origen. */
    val approx: Boolean = false,
)

data class OriginResult(
    val query: String, val first: ValueHit?, val origin: ValueHit?, val outsideTrace: Boolean,
    val path: List<ValueHit>, val total: Int, val truncated: Boolean,
    /** Primera candidata a origen aunque `first` sea un argumento (informativo; NO es el origen si [outsideTrace]). */
    val firstCandidate: ValueHit? = null,
    /** El valor apareció como ENTRADA (arg/clave, rol 0..249) de una op crypto hookeada (evento `crypto` o captura Cipher/Mac/MessageDigest/Signature): pista de que es clave/dato de cifrado, no la salida. */
    val cryptoArg: Boolean = false,
)

/**
 * Núcleo puro de "¿de dónde salió este valor?": consulta FTS, construcción de apariciones y análisis. La parte con
 * `SessionStore`/FTS/capturas (`find`, `findObject`) la cablea la Task 4 sobre estas funciones.
 *
 * Origen = la PRIMERA aparición (por `ts`, luego src y seq) que sea retorno (rol 255), valor de gancho (src 1) o
 * respuesta de red (src 2, rol 301). Si la primera de todas no es de esas (es un argumento o un pedido),
 * `outsideTrace = true` ("origen fuera de la traza") y `origin = null` (un retorno posterior que solo devuelve su argumento
 * no es el origen); la primera candidata posterior queda en `firstCandidate`.
 * Recorrido = todas las apariciones después de la primera, plegando seguidas iguales (mismo src, rol y etiqueta → "×N").
 *
 * MEMORIA: las `hitsFrom*` reciben la consulta y devuelven solo apariciones que la CONTIENEN, con `value` recortado a
 * una ventana de [WINDOW] caracteres alrededor de la coincidencia; la Task 4 debe poner LIMIT a los candidatos FTS
 * (un token común en 1M eventos daría cientos de miles) y a cada lectura de ganchos/red.
 * Los ganchos de red (`net.*`) NO dan apariciones src 1 (`skipNet`): el intercambio HTTP ya cubre esos bytes con el
 * texto decodificado y su propio rol 301 (si no, un `tls.read` anterior ganaría como "gancho" al origen "respuesta de…").
 *
 * Complejidad de [analyze]: O(n log n) por el orden (n = apariciones candidatas, ya acotadas por el FTS), O(n · |texto|)
 * por verificar "contiene"; el recorrido se corta en `limit` filas (`truncated`).
 */
object ValueOrigin {
    private const val MAX_TOKENS = 32
    const val WINDOW = 200
    /** Clases JCA primitivas: una captura o evento `crypto` sobre ellas con rol de argumento = el valor es entrada/clave de cifrado. */
    private val CRYPTO_CLASSES = setOf("Cipher", "Mac", "MessageDigest", "Signature", "KeyAgreement")

    /** [text] recortado a ~[WINDOW] caracteres alrededor de la primera coincidencia de [q]; null si no la contiene. [q] null = sin filtro. */
    fun window(text: String, q: String?, caseSensitive: Boolean = true): String? {
        if (q == null) return text.take(WINDOW)
        val i = text.indexOf(q, ignoreCase = !caseSensitive)
        if (i < 0) return null
        if (text.length <= WINDOW) return text
        val from = (i - (WINDOW - q.length) / 2).coerceIn(0, text.length - WINDOW).coerceAtMost(i)
        return text.substring(from, minOf(text.length, maxOf(from + WINDOW, i + q.length)))
    }

    /** Frase FTS: tokens alfanuméricos entre comillas, el último con `*` (prefijo). Texto sin tokens → "". */
    fun ftsQuery(text: String): String {
        val toks = text.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.take(MAX_TOKENS)
        if (toks.isEmpty()) return ""
        val q = toks.joinToString(" ") { it.replace("\"", "\"\"") }
        return "\"$q*\""
    }

    fun isOriginCandidate(h: ValueHit): Boolean = h.role == ValueExtractor.ROLE_RET || h.src == 1 || (h.src == 2 && h.role == ValueExtractor.ROLE_RESP)

    fun analyze(query: String, hits: List<ValueHit>, caseSensitive: Boolean = true, limit: Int = 200, capped: Boolean = false): OriginResult {
        val found = hits.filter { it.approx || it.value.contains(query, ignoreCase = !caseSensitive) }
            .sortedWith(compareBy({ it.ts }, { it.src }, { it.seq }, { it.role }))
        val first = found.firstOrNull { !it.approx }
        val cand = found.firstOrNull { !it.approx && isOriginCandidate(it) }
        val outside = first != null && !isOriginCandidate(first)
        val folded = fold(if (first == null) found else found.dropWhile { it !== first }.drop(1))
        return OriginResult(
            query, first, if (outside) null else cand, outsideTrace = outside,
            path = folded.take(limit), total = found.size, truncated = folded.size > limit || capped, firstCandidate = cand,
        )
    }

    private fun fold(hits: List<ValueHit>): List<ValueHit> {
        val out = ArrayList<ValueHit>()
        var run = 0
        for (h in hits) {
            val last = out.lastOrNull()
            if (last != null && last.src == h.src && last.role == h.role && last.label.substringBeforeLast(" ×") == h.label) {
                run++
                out[out.size - 1] = last.copy(label = "${h.label} ×$run")
            } else { run = 1; out += h }
        }
        return out
    }

    // ---- apariciones (etiquetas en español) ----

    fun hitsFromEvent(
        seq: Long, m: AgentMessage, methodName: (Long) -> String, query: String? = null, caseSensitive: Boolean = true,
    ): List<ValueHit> = when (m) {
        is AgentMessage.Enter -> ValueExtractor.fromEvent(seq, m).mapNotNull { d ->
            val role = ValueExtractor.decode(d.docid).third
            window(d.text, query, caseSensitive)?.let { ValueHit(m.ts, 0, seq, role, m.tid, "→ arg$role de ${methodName(m.key)}", it) }
        }
        is AgentMessage.Exit -> ValueExtractor.fromEvent(seq, m).mapNotNull { d ->
            window(d.text, query, caseSensitive)?.let {
                ValueHit(m.ts, 0, seq, ValueExtractor.ROLE_RET, m.tid, "← retorno de ${methodName(m.key)}", it)
            }
        }
        else -> emptyList()
    }

    fun hitsFromHook(
        seq: Long, h: AgentMessage.Hook, def: AgentMessage.HookDef?, query: String? = null, caseSensitive: Boolean = true,
        skipNet: Boolean = true,
    ): List<ValueHit> {
        if (skipNet && def?.category == "net") return emptyList()
        return ValueExtractor.fromHook(seq, h, def?.name).mapNotNull { d ->
            window(d.text, query, caseSensitive)?.let {
                ValueHit(h.ts, 1, seq, ValueExtractor.decode(d.docid).third, h.tid, "gancho ${def?.name ?: "#" + h.hookId}", it)
            }
        }
    }

    // ---- con el almacén (Task 4) ----

    /** Tope de candidatos del FTS (un token común en 1M eventos daría cientos de miles). shortcut: van por docid (≈ seq), no por ts; sube el tope si hace falta. */
    const val MAX_CANDIDATES = 2000

    private fun short(full: String) = full.substringBeforeLast('.').substringAfterLast('.') + "." + full.substringAfterLast('.')

    /**
     * Dónde apareció [text] en la sesión: FTS (`val_fts`, del indexador DE ESA sesión: `store.analysisIndexer`, nunca uno propio)
     * para traza, ganchos y red; capturas por `capture_text` (no están en el FTS). Traza y ganchos se verifican con "contiene". Los
     * candidatos de red solo por prefijo FTS quedan `approx` (en el recorrido, "(aproximada)", nunca origen). `truncated` también
     * indica que se alcanzó el tope de candidatos ([MAX_CANDIDATES]) del FTS o de las capturas.
     */
    suspend fun find(
        store: SessionStore, sessionId: Long, text: String, names: NameResolver,
        caseSensitive: Boolean = true, limit: Int = 200,
    ): OriginResult {
        store.analysisIndexer(sessionId).ensureIndexed()
        val hits = ArrayList<ValueHit>()
        var capped = false
        var cryptoArg = false
        val fq = ftsQuery(text)
        if (fq.isNotEmpty()) {
            val db = store.readableDatabase
            val fts = AnalysisSchema.valFts(sessionId)
            fun docids(q: String) = db.rawQuery("SELECT docid FROM $fts WHERE v MATCH ? ORDER BY docid LIMIT $MAX_CANDIDATES", arrayOf(q)).use { c ->
                buildList { while (c.moveToNext()) add(c.getLong(0)) }
            }
            val all = docids(fq).map { ValueExtractor.decode(it) }
            capped = all.size >= MAX_CANDIDATES
            // Red: el FTS no guarda contenido, así que se verifica con la frase EXACTA (sin '*'): un hit solo por prefijo ("tok" ~ "token123") es aproximado.
            // shortcut: la frase exacta casa por tokens (a-b == a b) y no distingue mayúsculas; un hit de red exacto puede ser algo más laxo que "contiene".
            val exact: Set<Long> by lazy { docids(fq.removeSuffix("*\"") + "\"").toSet() }
            val methods = store.methods(sessionId)
            val defs by lazy { store.hookDefs(sessionId) }
            val mname = { k: Long -> methods[k]?.let { short(names.method(it)) } ?: ("0x" + java.lang.Long.toHexString(k)) }
            for ((seq, src, role) in all.distinctBy { if (it.second == 2) it else Triple(it.first, it.second, 0) }) when (src) {
                0 -> store.events(sessionId, seq - 1, 1).firstOrNull { it.seq == seq }?.let { hits += hitsFromEvent(seq, it.message, mname, text, caseSensitive) }
                1 -> store.hooks(sessionId, seq - 1, 1).firstOrNull { it.seq == seq }?.let {
                    val d = defs[it.hook.hookId]
                    val hs = hitsFromHook(seq, it.hook, d, text, caseSensitive)
                    hits += hs
                    if (d?.category == "crypto" && hs.any { h -> h.role in 0..249 }) cryptoArg = true
                }
                // Para src 2 el "seq" del docid es el id de net_x (un intercambio); el seq del hit sigue siendo last_seq.
                2 -> db.rawQuery("SELECT method, path, start_ts, end_ts, last_seq FROM net_x WHERE session_id=? AND id=?", arrayOf("$sessionId", "$seq")).use { c ->
                    while (c.moveToNext()) {
                        val resp = role == ValueExtractor.ROLE_RESP
                        val ok = ValueExtractor.docid(seq, 2, role) in exact
                        hits += ValueHit(
                            if (resp) c.getLong(3) else c.getLong(2), 2, c.getLong(4), if (resp) ValueExtractor.ROLE_RESP else ValueExtractor.ROLE_REQ, 0,
                            (if (resp) "respuesta de " else "pedido de ") + "${c.getString(0)} ${c.getString(1)}" + (if (ok) "" else " (aproximada)"), text, approx = !ok,
                        )
                    }
                }
            }
        }
        // Capturas: se verifica con el texto indexado (capture_text.text_lc), sin cargar copias; las MÁS ANTIGUAS primero (la primera aparición).
        // shortcut: text_lc va en minúsculas, así que las capturas son siempre insensibles a mayúsculas (aunque no pases --ci).
        val lc = text.trim().lowercase().take(CaptureStore.MAX_QUERY)
        if (lc.isNotEmpty()) {
            val seen = HashSet<Long>()
            store.readableDatabase.rawQuery(
                "SELECT c.id, c.ts, c.tid, c.name, t.path FROM capture_text t JOIN captures c ON c.session_id=t.session_id AND c.id=t.capture_id " +
                    "WHERE t.session_id=? AND instr(t.text_lc,?)>0 ORDER BY c.id, t.path LIMIT ${MAX_CANDIDATES + 1}",
                arrayOf("$sessionId", lc),
            ).use { c ->
                var n = 0
                while (c.moveToNext()) {
                    if (++n > MAX_CANDIDATES) { capped = true; break }
                    if (!seen.add(c.getLong(0))) continue  // la primera ruta que casa decide el rol
                    val path = c.getString(4)
                    val step = path.substringBefore('.').substringBefore('[')
                    val role = when { step == "ret" -> ValueExtractor.ROLE_RET; step == "this" -> 256; else -> step.removePrefix("arg").toIntOrNull() ?: 0 }
                    hits += ValueHit(c.getLong(1), 3, c.getLong(0), role, c.getInt(2), "captura ${c.getString(3)} $path", text)
                    if (role in 0..249 && c.getString(3).removePrefix("capp.").removePrefix("cap.").substringBefore('.') in CRYPTO_CLASSES) cryptoArg = true
                }
            }
        }
        return analyze(text, hits, caseSensitive, limit, capped).copy(cryptoArg = cryptoArg)
    }

    /** Apariciones de un objeto `Clase@hash` (vía [ObjectQueries]; el índice de objetos lo mantiene el store). */
    suspend fun findObject(store: SessionStore, sessionId: Long, classSig: String, hash: Int, names: NameResolver, limit: Int = 200): OriginResult {
        store.ensureIndexed(sessionId, store.maxSeq(sessionId, "events"))
        val q = "$classSig@$hash"
        val occ = ObjectQueries.occurrences(store, sessionId, hash, classSig, Long.MIN_VALUE, MAX_CANDIDATES, names)
        return analyze(q, occ.map { ValueHit(it.ts, it.src, it.seq, it.role, 0, it.label, q) }, true, limit)
    }
}
