package com.lordmacu.inspector.store

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `.inspector` = ZIP con `manifest.json`, `session.db` (una sola sesión) y `shots/<id>.png`. Solo exportación: la importación
 * se descartó por decisión del dueño (2026-12-02).
 */
object SessionArchive {
    const val FORMAT = 1

    /** Tablas con `session_id` que viajan (v6 de memoria y v7 de análisis incluidas; `val_fts_<id>` no). `sessions` va primero: su fila define el id. */
    val TABLES: List<String> = listOf(
        "sessions", "methods", "threads", "events", "hook_defs", "hooks", "screens", "ui_marks", "obj_refs", "ui_snapshots",
    ) + SessionStore.MEM_TABLES + SessionStore.ANA_TABLES + listOf("iv_rules", "iv_log", "iv_parks")

    private fun columns(db: SQLiteDatabase, schema: String, table: String): List<String> =
        db.rawQuery("PRAGMA $schema.table_info($table)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }

    /** Solo para exportar: `INSERT … SELECT` entre la base temporal propia y la viva adjuntada a ella. */
    private fun copyTable(db: SQLiteDatabase, table: String, oldId: Long) {
        val key = if (table == "sessions") "id" else "session_id"
        val have = columns(db, "src", table).toSet()
        val cols = columns(db, "main", table).filter { it in have }.joinToString(",")
        db.execSQL("INSERT INTO main.$table($cols) SELECT $cols FROM src.$table WHERE $key=?", arrayOf<Any>(oldId))
    }

    fun export(
        store: SessionStore, sessionId: Long, shotsDir: File, out: OutputStream, tmpDir: File,
        cancelled: () -> Boolean = { false },
    ) {
        val info = store.sessions().firstOrNull { it.id == sessionId } ?: throw IllegalArgumentException("sesión $sessionId inexistente")
        tmpDir.mkdirs()
        val tmp = File.createTempFile("exp", ".db", tmpDir)
        fun check() { if (cancelled()) throw java.util.concurrent.CancellationException("exportación cancelada") }
        try {
            var shotIds = emptyList<Long>()
            val dst = SQLiteDatabase.openOrCreateDatabase(tmp, null)
            try {
                SessionStore.createSchema(dst)
                dst.execSQL("PRAGMA user_version=${SessionStore.SCHEMA_VERSION}")
                // ATTACH fuera de transacción (SQLite no lo permite dentro de una); la copia va en una sola, para leer una foto coherente.
                dst.execSQL("ATTACH DATABASE ? AS src", arrayOf<Any>(store.readableDatabase.path))
                try {
                    dst.beginTransaction()
                    try {
                        for (t in TABLES) { check(); copyTable(dst, t, sessionId) }
                        // la FTS de valores (val_fts_<id>) no viaja: sin marcas de agua, quien abra la copia reindexa desde cero
                        dst.execSQL("UPDATE main.sessions SET ana_event_seq=0, ana_hook_seq=0")
                        // los ids de capturas salen de la misma foto coherente que la base exportada
                        shotIds = dst.rawQuery("SELECT id FROM ui_snapshots", null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
                        dst.setTransactionSuccessful()
                    } finally { dst.endTransaction() }
                } finally {
                    dst.execSQL("DETACH DATABASE src")
                }
            } finally {
                dst.close()
            }
            val manifest = JSONObject()
                .put("format", FORMAT).put("pkg", store.databaseName.removeSuffix(".db")).put("versionName", info.versionName)
                .put("schema", SessionStore.SCHEMA_VERSION).put("name", info.name).put("startedAt", info.startedAt)
                .put("endedAt", info.endedAt ?: JSONObject.NULL).put("events", info.eventCount).put("hooks", info.hookCount)
                .put("dropped", info.dropped).put("nativeLibs", info.nativeLibs ?: JSONObject.NULL)
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toString().toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("session.db")); tmp.inputStream().use { i ->
                    val buf = ByteArray(64 * 1024)
                    while (true) { val n = i.read(buf); if (n < 0) break; check(); z.write(buf, 0, n) }
                }
                z.closeEntry()
                for (id in shotIds) {
                    check()
                    val f = File(shotsDir, "$id.png")
                    if (!f.isFile) continue
                    z.putNextEntry(ZipEntry("shots/$id.png")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                }
            }
        } finally {
            tmp.delete()
        }
    }
}
