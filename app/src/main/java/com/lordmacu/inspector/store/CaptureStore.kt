package com.lordmacu.inspector.store

import android.database.sqlite.SQLiteDatabase
import com.lordmacu.inspector.capture.CaptureIndexer
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.CaptureEntry
import com.lordmacu.inspector.ui.bubble.captureSummary
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.CopyCodec
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.ProtocolException
import com.lordmacu.inspector.wire.WireValue
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Una captura tal como está en la base (CRUDA: nombres ofuscados dentro de [copies]; se traduce al mostrar, en CaptureRepo). [copies] va vacío en list/search. */
class RawCapture(
    val id: Long, val ts: Long, val tid: Int, val hookId: Int, val name: String, val sig: String, val phase: Int,
    val omitted: Int, val truncated: Int, val flags: Int, val summary: String, val copies: ByteArray,
)

/** Contadores acumulados de un gancho de captura (omitidas = disparos que el agente no copió; recortadas = copias con algo recortado). */
data class CaptureHookCounts(val hookId: Int, val name: String, val omitted: Long, val trimmed: Long)

/**
 * Capturas de objetos (tablas `captures`, `capture_text` y `capture_hooks`, schema v6). Las escribe [SessionStore.appendBatch] con [Writer],
 * en la misma transacción que los eventos del lote; aquí solo se lee. Las consultas no van en el hilo principal (quien llama usa IO).
 */
class CaptureStore(private val store: SessionStore) {
    private val cols = "id,ts,tid,hook_id,name,sig,phase,omitted,truncated,flags,summary"

    fun get(sessionId: Long, id: Long): RawCapture? =
        store.readableDatabase.rawQuery("SELECT $cols,copies FROM captures WHERE session_id=? AND id=?", arrayOf("$sessionId", "$id"))
            .use { c -> if (c.moveToFirst()) raw(c, c.getBlob(11)) else null }

    /** `name=? OR name LIKE ?||'\_%'` por cada nombre de gancho (el sufijo `_hash` desambigua sobrecargas); vacío = sin filtro. */
    private fun nameClause(names: List<String>, exact: Boolean = false): Pair<String, List<String>> {
        if (names.isEmpty()) return "" to emptyList()
        // exact: nombres ya resueltos desde los ganchos instalados; sin prefijo (cap.Token.read no debe traer cap.Token.read_cached)
        if (exact) return names.joinToString(",", " AND name IN (", ")") { "?" } to names
        val clause = names.joinToString(" OR ", " AND (", ")") { "name=? OR name LIKE ? ESCAPE '\\' OR name LIKE ? ESCAPE '\\'" }
        // prefijo: `_%` (sufijo legacy de sobrecarga) y `.%` (sufijo marcado actual `.h<hash>`)
        return clause to names.flatMap { n -> val e = n.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); listOf(n, e + "\\_%", "$e.%") }
    }

    /** Firmas (descriptor crudo) con que se grabó cada gancho de [names] (solo esos: no recorre el resto de la sesión). */
    fun sigsByHook(sessionId: Long, names: Collection<String>): Map<String, Set<String>> {
        if (names.isEmpty()) return emptyMap()
        return store.readableDatabase.rawQuery("SELECT DISTINCT name, sig FROM captures WHERE session_id=? AND name IN (${names.joinToString(",") { "?" }})", (listOf("$sessionId") + names).toTypedArray()).use { c ->
            buildMap<String, MutableSet<String>> { while (c.moveToNext()) getOrPut(c.getString(0)) { HashSet() }.add(c.getString(1)) }
        }
    }

    /** Orden ascendente por id desde [afterId] (paginación hacia delante); [names] = nombres de gancho (`cap.Clase.método`). Sin copias. */
    fun list(sessionId: Long, names: List<String> = emptyList(), afterId: Long = 0, limit: Int = 50, exact: Boolean = false): List<RawCapture> {
        val (clause, nargs) = nameClause(names, exact)
        val args = (listOf("$sessionId", "$afterId") + nargs + "${limit.coerceIn(1, MAX_PAGE)}").toTypedArray()
        return rows("SELECT $cols FROM captures WHERE session_id=? AND id>?$clause ORDER BY id LIMIT ?", args)
    }

    /** Capturas disparadas dentro del CALL observado [callId] (reqId del agente; ver [CALL_SHIFT]), ascendentes desde [afterId]; el filtro va ANTES del límite. */
    fun listByCall(sessionId: Long, callId: Int, afterId: Long = 0, limit: Int = 50): List<RawCapture> =
        rows("SELECT $cols FROM captures WHERE session_id=? AND id>? AND (flags >> $CALL_SHIFT)=${callId.toLong() and CALL_MASK} ORDER BY id LIMIT ?",
            arrayOf("$sessionId", "$afterId", "${limit.coerceIn(1, MAX_PAGE)}"))

    /** Las [limit] capturas más nuevas (id descendente), opcionalmente de un solo gancho (incluye sobrecargas con sufijo); sin copias. */
    fun latest(sessionId: Long, name: String? = null, limit: Int = 200): List<RawCapture> {
        val (clause, nargs) = nameClause(listOfNotNull(name))
        val args = (listOf("$sessionId") + nargs + "${limit.coerceIn(1, MAX_SEARCH)}").toTypedArray()
        return rows("SELECT $cols FROM captures WHERE session_id=?$clause ORDER BY id DESC LIMIT ?", args)
    }

    /** Capturas con algún texto indexado que contenga [textLc] (ya en minúsculas), más nuevas primero; la página siguiente = [beforeId] del último id. [names] filtra en SQL (como [list]). Sin copias. */
    fun search(sessionId: Long, textLc: String, limit: Int = MAX_SEARCH, beforeId: Long = Long.MAX_VALUE, names: List<String> = emptyList(), exact: Boolean = false): List<RawCapture> {
        if (textLc.isEmpty()) return emptyList()
        val (clause, nargs) = nameClause(names, exact)
        return rows(
            "SELECT $cols FROM captures WHERE session_id=? AND id<?$clause AND id IN (SELECT capture_id FROM capture_text WHERE session_id=? AND instr(text_lc,?)>0) " +
                "ORDER BY id DESC LIMIT ?",
            (listOf("$sessionId", "$beforeId") + nargs + listOf("$sessionId", textLc.take(MAX_QUERY), "${limit.coerceIn(1, MAX_SEARCH)}")).toTypedArray(),
        )
    }

    /** Contadores acumulados por gancho (los últimos que mandó el agente). */
    fun hookCounts(sessionId: Long): List<CaptureHookCounts> =
        store.readableDatabase.rawQuery("SELECT hook_id,name,omitted,trimmed FROM capture_hooks WHERE session_id=? ORDER BY hook_id", arrayOf("$sessionId"))
            .use { c -> buildList { while (c.moveToNext()) add(CaptureHookCounts(c.getInt(0), c.getString(1), c.getLong(2), c.getLong(3))) } }

    private fun rows(sql: String, args: Array<String>): List<RawCapture> =
        store.readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(raw(c, ByteArray(0))) } }

    private fun raw(c: android.database.Cursor, copies: ByteArray) = RawCapture(
        c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getString(4), c.getString(5), c.getInt(6),
        c.getInt(7), c.getInt(8), c.getInt(9), c.getString(10), copies,
    )

    /**
     * Vuelve a indexar el texto y el resumen de las capturas de [sessionId] con [names] (p. ej. al llegar el mapping después de grabar).
     * Transacciones pequeñas de [CHUNK] capturas; para si [active] devuelve false; [SessionDeletedException] si la sesión se borra.
     * Bloqueante: fuera del hilo principal. Devuelve cuántas reindexó.
     */
    fun reindex(sessionId: Long, names: NameResolver, active: () -> Boolean = { true }): Int {
        val db = store.writableDatabase
        var after = 0L; var n = 0
        var done = 0L
        while (active()) {
            db.beginTransaction()
            try {
                if (!db.rawQuery("SELECT 1 FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() }) throw SessionDeletedException(sessionId)
                val ids = db.rawQuery("SELECT id FROM captures WHERE session_id=? AND id>? ORDER BY id LIMIT $CHUNK", arrayOf("$sessionId", "$after"))
                    .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
                if (ids.isEmpty()) return n
                var bytes = 0L
                for (id in ids) {
                    if (bytes >= CHUNK_BYTES) break  // trozo por bytes además de por cantidad (cada copia puede pesar cientos de KiB)
                    done = id
                    val r = get(sessionId, id) ?: continue
                    bytes += r.copies.size
                    val copies = unpack(r.copies).mapNotNull { decodeOrNull(it) }
                    db.execSQL("DELETE FROM capture_text WHERE session_id=? AND capture_id=?", arrayOf<Any>(sessionId, id))
                    for ((p, t) in CaptureIndexer.texts(copies, names))
                        db.execSQL("INSERT OR IGNORE INTO capture_text(session_id,capture_id,path,text_lc) VALUES(?,?,?,?)", arrayOf<Any>(sessionId, id, p, t))
                    db.execSQL("UPDATE captures SET summary=? WHERE session_id=? AND id=?", arrayOf<Any>(summaryOf(r.ts, r.phase, r.name, copies, r.omitted.toLong(), names), sessionId, id))
                    n++
                }
                after = done
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return n
    }

    /** Escritor de un lote: sentencias compiladas, siguiente id por sesión y contadores por gancho. Falla con [SessionDeletedException] si la sesión no existe. */
    class Writer(private val db: SQLiteDatabase, private val sessionId: Long, private val names: NameResolver) : AutoCloseable {
        private var nextId: Long
        private val ins = db.compileStatement(
            "INSERT INTO captures(session_id,id,ts,tid,hook_id,name,sig,phase,omitted,truncated,flags,summary,copies) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
        )
        private val txt = db.compileStatement("INSERT OR IGNORE INTO capture_text(session_id,capture_id,path,text_lc) VALUES(?,?,?,?)")
        private val hookNames = HashMap<Int, String>()
        private val counts = HashMap<Int, LongArray>()  // hookId -> [omitidas, recortadas] acumuladas (las últimas vistas en este lote)

        init {
            if (!db.rawQuery("SELECT 1 FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() }) {
                ins.close(); txt.close()
                throw SessionDeletedException(sessionId)
            }
            nextId = db.rawQuery("SELECT COALESCE(MAX(id),0) FROM captures WHERE session_id=?", arrayOf("$sessionId")).use { it.moveToFirst(); it.getLong(0) }
        }

        fun onDef(d: AgentMessage.HookDef) { hookNames[d.hookId] = d.name }

        private fun nameOf(hookId: Int): String = hookNames.getOrPut(hookId) {
            db.rawQuery("SELECT name FROM hook_defs WHERE session_id=? AND hook_id=?", arrayOf("$sessionId", "$hookId")).use { if (it.moveToFirst()) it.getString(0) else "" }
        }

        /** Una captura (con copias) se guarda; el resumen por segundo (sin copias) solo actualiza los contadores. Devuelve true si guardó una captura. */
        fun add(m: AgentMessage.Hook): Boolean {
            val omitted = (m.values.getOrNull(0) as? WireValue.IntV)?.v
            val trimmed = (m.values.getOrNull(1) as? WireValue.IntV)?.v
            if (omitted != null && trimmed != null) counts[m.hookId] = longArrayOf(omitted.toLong() and 0xFFFFFFFFL, trimmed.toLong() and 0xFFFFFFFFL)
            val blobs = m.values.filterIsInstance<WireValue.Bytes>().map { it.data }
            if (blobs.isEmpty()) return false
            val sig = (m.values.getOrNull(2) as? WireValue.Str)?.text ?: ""
            val copies = blobs.mapNotNull { decodeOrNull(it) }
            val truncated = (blobs.size - copies.size) + copies.count { it.truncated || it.flags != 0 }
            val flags = copies.fold(0) { a, c -> a or c.flags }
            val tagged = flags.toLong() or ((m.objId and CALL_MASK) shl CALL_SHIFT)  // reqId completo de 32 bits; 0 = sin etiquetar
            val id = ++nextId
            val name = nameOf(m.hookId)
            ins.run {
                clearBindings(); bindLong(1, sessionId); bindLong(2, id); bindLong(3, m.ts); bindLong(4, m.tid.toLong()); bindLong(5, m.hookId.toLong())
                bindString(6, name); bindString(7, sig); bindLong(8, m.phase.toLong()); bindLong(9, omitted?.toLong() ?: 0L)
                bindLong(10, truncated.toLong()); bindLong(11, tagged); bindString(12, summaryOf(m.ts, m.phase, name, copies, omitted?.toLong() ?: 0L, names))
                bindBlob(13, pack(blobs)); executeInsert()
            }
            for ((path, text) in CaptureIndexer.texts(copies, names)) txt.run {
                clearBindings(); bindLong(1, sessionId); bindLong(2, id); bindString(3, path); bindString(4, text); executeInsert()
            }
            return true
        }

        /** Guarda los contadores de los ganchos vistos en el lote (misma transacción). */
        fun flushCounts() {
            for ((hookId, c) in counts) db.execSQL(
                "INSERT OR REPLACE INTO capture_hooks(session_id,hook_id,name,omitted,trimmed) VALUES(?,?,?,?,?)",
                arrayOf<Any>(sessionId, hookId, nameOf(hookId), c[0], c[1]),
            )
            counts.clear()
        }

        override fun close() { ins.close(); txt.close() }
    }

    companion object {
        const val CATEGORY = "capture"
        const val MAX_PAGE = 200
        /** El reqId (32 bits, nunca 0) del CALL observado vive en los bits 8..39 de `flags` (bits 0..7 = flags de copia). */
        const val CALL_SHIFT = 8
        const val CALL_MASK = 0xFFFFFFFFL
        const val MAX_SEARCH = 200
        const val MAX_QUERY = 200
        private const val CHUNK = 50
        private const val CHUNK_BYTES = 256L shl 10

        private fun decodeOrNull(b: ByteArray): ObjCopy? = try { CopyCodec.decode(b) } catch (_: ProtocolException) { null }

        /** Una línea con la primera copia (nombres reales con [names]); se guarda al escribir para listar sin decodificar. */
        fun summaryOf(ts: Long, phase: Int, name: String, copies: List<ObjCopy>, omitted: Long, names: NameResolver): String =
            // HOOK.ts es CLOCK_MONOTONIC (ns), no hora de pared: se quita la hora que antepone captureSummary (la fila lleva ts).
            copies.firstOrNull()?.let { captureSummary(CaptureEntry(ts, phase == 1, name, it, omitted, 0), names).substringAfter(" · ") } ?: "(copia ilegible)"

        /** `u16 n` + `(u32 largo, copia) x n`, las copias tal como llegaron. */
        fun pack(copies: List<ByteArray>): ByteArray {
            val n = copies.take(0xFFFF)
            val b = ByteBuffer.allocate(2 + n.sumOf { 4 + it.size }).order(ByteOrder.LITTLE_ENDIAN)
            b.putShort(n.size.toShort())
            n.forEach { b.putInt(it.size); b.put(it) }
            return b.array()
        }

        fun unpack(blob: ByteArray): List<ByteArray> {
            val b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
            if (b.remaining() < 2) return emptyList()
            val out = ArrayList<ByteArray>()
            repeat(b.short.toInt() and 0xFFFF) {
                if (b.remaining() < 4) return out
                val len = b.int
                if (len < 0 || len > b.remaining()) return out
                out.add(ByteArray(len).also { b.get(it) })
            }
            return out
        }
    }
}
