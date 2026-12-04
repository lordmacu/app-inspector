package com.lordmacu.inspector.store

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException

/** Tablas v7 del análisis (índice de valores, red, traspasos, perfil). Solo crea: idempotente y sin tocar nada existente. */
object AnalysisSchema {
    private const val FK = "session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE"

    /** SOLO PRUEBAS: el tokenizador con este nombre falla como si no existiera (ejercita el respaldo `simple`). */
    @Volatile internal var failTokenizerForTest: String? = null

    fun upgrade(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS net_x($FK, id INTEGER NOT NULL, conn_id INTEGER NOT NULL, method TEXT NOT NULL, " +
                "url TEXT NOT NULL, host TEXT NOT NULL, path TEXT NOT NULL, endpoint TEXT NOT NULL, status INTEGER NOT NULL, " +
                "req_bytes INTEGER NOT NULL, resp_bytes INTEGER NOT NULL, start_ts INTEGER NOT NULL, end_ts INTEGER NOT NULL, " +
                "last_seq INTEGER NOT NULL, PRIMARY KEY(session_id, id))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS async_edges($FK, kind TEXT NOT NULL, key INTEGER NOT NULL, post_tid INTEGER NOT NULL, " +
                "post_ts INTEGER NOT NULL, run_tid INTEGER NOT NULL, run_start INTEGER NOT NULL, run_end INTEGER)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_async_edges_post ON async_edges(session_id, post_tid, post_ts)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS prof_methods($FK, key INTEGER NOT NULL, calls INTEGER NOT NULL, total_ns INTEGER NOT NULL, " +
                "self_ns INTEGER NOT NULL, max_ns INTEGER NOT NULL, threw INTEGER NOT NULL, PRIMARY KEY(session_id, key))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS prof_nodes($FK, id INTEGER NOT NULL, parent INTEGER NOT NULL, tid INTEGER NOT NULL, " +
                "key INTEGER NOT NULL, calls INTEGER NOT NULL, total_ns INTEGER NOT NULL, self_ns INTEGER NOT NULL, " +
                "PRIMARY KEY(session_id, id))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS prof_jank($FK, id INTEGER NOT NULL, tid INTEGER NOT NULL, start_ts INTEGER NOT NULL, " +
                "end_ts INTEGER NOT NULL, key INTEGER NOT NULL, source INTEGER NOT NULL, PRIMARY KEY(session_id, id))",
        )
        for (c in listOf("ana_event_seq", "ana_hook_seq", "prof_done", "ana_fmt")) {
            if (!hasColumn(db, "sessions", c)) db.execSQL("ALTER TABLE sessions ADD COLUMN $c INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * Nombre de la tabla FTS4 sin contenido de la sesión (se crea si falta; `simple` si `unicode61` no está).
     * `automerge=8`: FTS4 fusiona de a 8 segmentos de forma incremental en inserts posteriores, en vez de hacer la
     * fusión completa de un nivel (16 segmentos) DENTRO de un INSERT (el pico de ~190 ms que medía la fase 5). Ver I3.
     */
    fun ensureValFts(db: SQLiteDatabase, sessionId: Long): String {
        val name = valFts(sessionId)
        for (tk in listOf("unicode61", "simple")) {
            try {
                if (failTokenizerForTest == tk) throw SQLiteException("unknown tokenizer: $tk")
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS $name USING fts4(content=\"\", v, tokenize=$tk)")
                db.execSQL("INSERT INTO $name($name) VALUES('automerge=8')")
                return name
            } catch (e: SQLiteException) {
                // solo el tokenizador ausente justifica el respaldo; cualquier otro error (disco lleno...) sube
                if (tk == "simple" || e.message?.contains("tokenizer", ignoreCase = true) != true) throw e
            }
        }
        return name
    }

    fun dropValFts(db: SQLiteDatabase, sessionId: Long) = db.execSQL("DROP TABLE IF EXISTS ${valFts(sessionId)}")

    /**
     * Renombra `val_fts_<id>` (y sus tablas sombra FTS4) a `val_fts_gone_<id>`, barato (no libera páginas). El `DROP`
     * de una FTS de decenas o cientos de MB libera cada página al WAL (Android compila con SQLITE_SECURE_DELETE), lo
     * que retiene el bloqueo de escritura cientos de ms o segundos. El vaciado real queda para [sweepGone] por lotes.
     * No-op si la tabla no existe. Un `val_fts_gone_<id>` anterior sin barrer (raro: [sweepGone] corre tras cada uso y
     * en `onOpen`) se descarta primero; ya estará casi vacío.
     */
    fun renameValFtsToGone(db: SQLiteDatabase, sessionId: Long) {
        val name = valFts(sessionId)
        if (!tableExists(db, name)) return
        val gone = "val_fts_gone_$sessionId"
        db.execSQL("DROP TABLE IF EXISTS $gone")
        db.execSQL("ALTER TABLE $name RENAME TO $gone")
    }

    /**
     * Barre las FTS renombradas por [renameValFtsToGone] (borrado interrumpido, `reset` o `delete`): vacía cada
     * `_segments` por lotes de [SEG_BATCH] filas (cada lote en su propia transacción corta, medida en [WriteHold]) y
     * recién entonces hace `DROP` de la tabla virtual (ya barato). Como `sweepShots`, corre en `onOpen`.
     */
    fun sweepGone(db: SQLiteDatabase) {
        val names = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'val\\_fts\\_gone\\_%' ESCAPE '\\' " +
                "AND sql LIKE 'CREATE VIRTUAL TABLE%'",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        for (name in names) runCatching {  // otro borrado (sesión distinta) pudo soltar esta tabla entre el SELECT y aquí
            val seg = "${name}_segments"
            while (true) {
                val removed = WriteHold.measured {
                    db.delete(seg, "blockid IN (SELECT blockid FROM $seg LIMIT $SEG_BATCH)", null)
                }
                if (removed == 0) break
            }
            db.execSQL("DROP TABLE IF EXISTS $name")  // los segmentos ya están vacíos: barato
        }
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name)).use { it.moveToFirst() }

    const val SEG_BATCH = 500

    fun valFts(sessionId: Long) = "val_fts_$sessionId"

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(1) == column) found = true
            found
        }
}
