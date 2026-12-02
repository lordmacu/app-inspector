package com.lordmacu.inspector.store

import android.database.sqlite.SQLiteDatabase
import com.lordmacu.inspector.capture.CaptureIndexer
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.CopyCodec
import com.lordmacu.inspector.wire.ProtocolException
import com.lordmacu.inspector.wire.WireValue
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Una captura tal como está en la base (CRUDA: nombres ofuscados dentro de [copies]; se traduce al mostrar, en CaptureRepo). */
class RawCapture(
    val id: Long, val ts: Long, val tid: Int, val hookId: Int, val name: String, val sig: String, val phase: Int,
    val omitted: Int, val truncated: Int, val flags: Int, val copies: ByteArray,
)

/**
 * Capturas de objetos (tablas `captures` y `capture_text`, schema v6). Las escribe [SessionStore.appendBatch] con [Writer], en la
 * misma transacción que los eventos del lote; aquí solo se lee. Las consultas no van en el hilo principal (quien llama usa IO).
 */
class CaptureStore(private val store: SessionStore) {

    fun get(sessionId: Long, id: Long): RawCapture? =
        store.readableDatabase.rawQuery(
            "SELECT id,ts,tid,hook_id,name,sig,phase,omitted,truncated,flags,copies FROM captures WHERE session_id=? AND id=?",
            arrayOf("$sessionId", "$id"),
        ).use { c -> if (c.moveToFirst()) raw(c) else null }

    /** Orden ascendente por id desde [afterId] (paginación hacia delante); [name] = nombre del gancho (`cap.Clase.método`). */
    fun list(sessionId: Long, name: String? = null, afterId: Long = 0, limit: Int = 50): List<RawCapture> {
        val where = "session_id=? AND id>?" + if (name != null) " AND name=?" else ""
        val args = listOfNotNull("$sessionId", "$afterId", name, "${limit.coerceIn(1, MAX_PAGE)}").toTypedArray()
        return fetch("SELECT id FROM captures WHERE $where ORDER BY id LIMIT ?", args, sessionId)
    }

    /** Capturas con algún texto indexado que contenga [textLc] (ya en minúsculas), más nuevas primero. */
    fun search(sessionId: Long, textLc: String, limit: Int = 200): List<RawCapture> {
        if (textLc.isEmpty()) return emptyList()
        return fetch(
            "SELECT id FROM captures WHERE session_id=? AND id IN (SELECT capture_id FROM capture_text WHERE session_id=? AND instr(text_lc,?)>0) " +
                "ORDER BY id DESC LIMIT ?",
            arrayOf("$sessionId", "$sessionId", textLc, "${limit.coerceIn(1, MAX_SEARCH)}"), sessionId,
        )
    }

    /** Primero solo los ids y luego cada fila: la copia puede pesar 60 KB x 9 y una ventana de cursor son ~2 MB. */
    private fun fetch(idsSql: String, args: Array<String>, sessionId: Long): List<RawCapture> {
        val ids = ArrayList<Long>()
        store.readableDatabase.rawQuery(idsSql, args).use { while (it.moveToNext()) ids.add(it.getLong(0)) }
        return ids.mapNotNull { get(sessionId, it) }
    }

    private fun raw(c: android.database.Cursor) = RawCapture(
        c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getString(4), c.getString(5), c.getInt(6),
        c.getInt(7), c.getInt(8), c.getInt(9), c.getBlob(10),
    )

    /** Escritor de un lote: sentencias compiladas y siguiente id por sesión. Falla con [SessionDeletedException] si la sesión no existe. */
    class Writer(private val db: SQLiteDatabase, private val sessionId: Long, private val names: () -> NameResolver) : AutoCloseable {
        private var nextId: Long
        private val ins = db.compileStatement(
            "INSERT INTO captures(session_id,id,ts,tid,hook_id,name,sig,phase,omitted,truncated,flags,copies) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
        )
        private val txt = db.compileStatement("INSERT OR IGNORE INTO capture_text(session_id,capture_id,path,text_lc) VALUES(?,?,?,?)")
        private val hookNames = HashMap<Int, String>()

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

        /** El resumen por segundo (sin copias) no es una captura: devuelve false y no escribe nada. */
        fun add(m: AgentMessage.Hook): Boolean {
            val blobs = m.values.filterIsInstance<WireValue.Bytes>().map { it.data }
            if (blobs.isEmpty()) return false
            val omitted = (m.values.getOrNull(0) as? WireValue.IntV)?.v ?: 0
            val sig = (m.values.getOrNull(2) as? WireValue.Str)?.text ?: ""
            val copies = blobs.mapNotNull { b -> try { CopyCodec.decode(b) } catch (_: ProtocolException) { null } }
            val truncated = (blobs.size - copies.size) + copies.count { it.truncated || it.flags != 0 }
            val flags = copies.fold(0) { a, c -> a or c.flags }
            val id = ++nextId
            ins.run {
                clearBindings(); bindLong(1, sessionId); bindLong(2, id); bindLong(3, m.ts); bindLong(4, m.tid.toLong()); bindLong(5, m.hookId.toLong())
                bindString(6, nameOf(m.hookId)); bindString(7, sig); bindLong(8, m.phase.toLong()); bindLong(9, omitted.toLong())
                bindLong(10, truncated.toLong()); bindLong(11, flags.toLong()); bindBlob(12, pack(blobs)); executeInsert()
            }
            for ((path, text) in CaptureIndexer.texts(copies, names())) txt.run {
                clearBindings(); bindLong(1, sessionId); bindLong(2, id); bindString(3, path); bindString(4, text); executeInsert()
            }
            return true
        }

        override fun close() { ins.close(); txt.close() }
    }

    companion object {
        const val CATEGORY = "capture"
        const val MAX_PAGE = 200
        const val MAX_SEARCH = 500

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
