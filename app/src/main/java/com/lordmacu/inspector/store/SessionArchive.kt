package com.lordmacu.inspector.store

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.lordmacu.inspector.daemon.PackageGuard
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Archivo `.inspector` rechazado: el mensaje va en español y se muestra tal cual. */
class ImportException(msg: String) : Exception(msg)

class ImportResult(val pkg: String, val sessionId: Long)

/**
 * `.inspector` = ZIP con `manifest.json`, `session.db` (una sola sesión) y `shots/<id>.png`. Un archivo importado es
 * no confiable: se valida entero en una copia temporal y la base de destino solo se toca al final, vía la API de SQLite
 * (nunca se ejecuta nada del archivo).
 */
object SessionArchive {
    const val FORMAT = 1
    private const val MAX_MANIFEST = 1L shl 20
    private const val MAX_SHOT = 64L shl 20
    private const val MAX_ENTRIES = 20_000

    /** Tablas con `session_id` que viajan (la fase 5 y siguientes la amplían). `sessions` va primero: su fila define el id. */
    val TABLES: List<String> = listOf(
        "sessions", "methods", "threads", "events", "hook_defs", "hooks", "screens", "ui_marks", "obj_refs", "ui_snapshots",
    )

    private val SHOT_RE = Regex("^shots/[0-9]{1,18}\\.png$")

    private fun columns(db: SQLiteDatabase, schema: String, table: String): List<String> =
        db.rawQuery("PRAGMA $schema.table_info($table)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }

    /**
     * `INSERT INTO main.T(cols) SELECT cols FROM src.T WHERE <clave>=[oldId]` con las columnas comunes (nombres que salen
     * de nuestro propio esquema). Con [newId] el id de la sesión se renumera: `sessions` deja que SQLite asigne el suyo.
     */
    private fun copyTable(db: SQLiteDatabase, src: String, table: String, oldId: Long, newId: Long?) {
        val isSessions = table == "sessions"
        val key = if (isSessions) "id" else "session_id"
        val have = columns(db, src, table).toSet()
        val cols = columns(db, "main", table).filter { it in have && !(isSessions && newId != null && it == "id") }
        val sel = cols.map { if (newId != null && !isSessions && it == key) "?" else it }
        val args = if (newId != null && !isSessions) arrayOf<Any>(newId, oldId) else arrayOf<Any>(oldId)
        db.execSQL("INSERT INTO main.$table(${cols.joinToString(",")}) SELECT ${sel.joinToString(",")} FROM $src.$table WHERE $key=?", args)
    }

    fun export(store: SessionStore, sessionId: Long, shotsDir: File, out: OutputStream, tmpDir: File) {
        val info = store.sessions().firstOrNull { it.id == sessionId } ?: throw IllegalArgumentException("sesión $sessionId inexistente")
        tmpDir.mkdirs()
        val tmp = File.createTempFile("exp", ".db", tmpDir)
        try {
            val dst = SQLiteDatabase.openOrCreateDatabase(tmp, null)
            try {
                SessionStore.createSchema(dst)
                dst.execSQL("PRAGMA user_version=${SessionStore.SCHEMA_VERSION}")
                // ATTACH fuera de transacción (SQLite no lo permite dentro de una).
                dst.execSQL("ATTACH DATABASE ? AS src", arrayOf<Any>(store.readableDatabase.path))
                try {
                    for (t in TABLES) copyTable(dst, "src", t, sessionId, null)
                } finally {
                    dst.execSQL("DETACH DATABASE src")
                }
            } finally {
                dst.close()
            }
            val shotIds = store.readableDatabase.rawQuery("SELECT id FROM ui_snapshots WHERE session_id=?", arrayOf("$sessionId"))
                .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            val manifest = JSONObject()
                .put("format", FORMAT).put("pkg", store.databaseName.removeSuffix(".db")).put("versionName", info.versionName)
                .put("schema", SessionStore.SCHEMA_VERSION).put("name", info.name).put("startedAt", info.startedAt)
                .put("endedAt", info.endedAt ?: JSONObject.NULL).put("events", info.eventCount).put("hooks", info.hookCount)
                .put("dropped", info.dropped).put("nativeLibs", info.nativeLibs ?: JSONObject.NULL)
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toString().toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("session.db")); tmp.inputStream().use { it.copyTo(z) }; z.closeEntry()
                for (id in shotIds) {
                    val f = File(shotsDir, "$id.png")
                    if (!f.isFile) continue
                    z.putNextEntry(ZipEntry("shots/$id.png")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                }
            }
        } finally {
            tmp.delete()
        }
    }

    /** Copia el flujo con tope por entrada; [budget] es lo que queda del total del archivo. */
    private fun copyCapped(input: InputStream, dst: File, perEntry: Long, budget: LongArray, what: String) {
        val buf = ByteArray(64 * 1024)
        var n = 0L
        dst.outputStream().use { o ->
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                n += r; budget[0] -= r
                if (n > perEntry || budget[0] < 0) bad("El archivo es demasiado grande ($what supera el límite permitido).")
                o.write(buf, 0, r)
            }
        }
    }

    private fun bad(msg: String): Nothing = throw ImportException(msg)

    /** [sourceName] queda en `imported_from`; [shotsDirFor] da la carpeta de capturas de la sesión nueva. */
    fun import(
        input: InputStream, expectedPkg: String?, tmpDir: File, storeFor: (String) -> SessionStore,
        shotsDirFor: (String, Long) -> File, sourceName: String = "archivo.inspector", maxBytes: Long = 2L shl 30,
    ): ImportResult {
        tmpDir.mkdirs()
        val work = Files.createTempDirectory(tmpDir.toPath(), "imp").toFile()
        try {
            // 1) Extraer a disco con validación de nombres y tamaños; nada toca la base de destino.
            val budget = longArrayOf(maxBytes)
            val shots = HashMap<String, File>()
            var manifestFile: File? = null
            var dbFile: File? = null
            var entries = 0
            try {
                ZipInputStream(input).use { z ->
                    while (true) {
                        val e = z.nextEntry ?: break
                        val name = e.name
                        if (++entries > MAX_ENTRIES) bad("El archivo tiene demasiadas entradas.")
                        if (name.startsWith("/") || name.startsWith("\\") || Regex("^[A-Za-z]:").containsMatchIn(name)) {
                            bad("El archivo contiene rutas absolutas: no es un .inspector válido.")
                        }
                        if (name.contains("..") || name.contains('\\') || name.contains('\u0000')) {
                            bad("El archivo contiene rutas no permitidas (..): no es un .inspector válido.")
                        }
                        if (e.isDirectory) continue
                        when {
                            name == "manifest.json" && manifestFile == null ->
                                File(work, "manifest.json").also { manifestFile = it; copyCapped(z, it, MAX_MANIFEST, budget, "manifest.json") }
                            name == "session.db" && dbFile == null ->
                                File(work, "session.db").also { dbFile = it; copyCapped(z, it, maxBytes, budget, "session.db") }
                            SHOT_RE.matches(name) && name !in shots ->
                                File(work, "shot-" + name.substringAfter('/')).also { shots[name] = it; copyCapped(z, it, MAX_SHOT, budget, name) }
                            else -> bad("El archivo contiene una entrada no permitida o repetida: $name.")
                        }
                    }
                }
            } catch (e: java.util.zip.ZipException) {
                bad("El archivo no es un .inspector válido (ZIP dañado).")
            }
            val mf = manifestFile ?: bad("Falta manifest.json: no es un .inspector válido.")
            val db0 = dbFile ?: bad("Falta session.db: no es un .inspector válido.")

            // 2) Manifest.
            val m = try { JSONObject(mf.readText()) } catch (e: JSONException) { bad("manifest.json está dañado.") }
            val format = m.optInt("format", -1)
            if (format < 1) bad("manifest.json no indica un formato válido.")
            if (format > FORMAT) bad("El archivo usa un formato más nuevo (v$format) que esta versión del Inspector (v$FORMAT): actualiza el Inspector.")
            val schema = m.optInt("schema", -1)
            if (schema < 1) bad("manifest.json no indica una versión de esquema válida.")
            if (schema > SessionStore.SCHEMA_VERSION) {
                bad("El archivo se creó con una versión más nueva del Inspector (esquema v$schema; esta versión entiende hasta v${SessionStore.SCHEMA_VERSION}): actualiza el Inspector.")
            }
            val pkg = m.optString("pkg", "")
            if (!PackageGuard.isValidName(pkg)) bad("El nombre de paquete del archivo no es válido.")
            if (expectedPkg != null && expectedPkg != pkg) bad("El archivo es de $pkg, no de $expectedPkg.")

            // 3) Base temporal: comprobar, migrar y validar.
            var oldId = 0L
            try {
                val db = SQLiteDatabase.openDatabase(db0.path, null, SQLiteDatabase.OPEN_READWRITE)
                try {
                    val ok = db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
                    if (!ok) bad("La base de datos del archivo está dañada.")
                    val ver = db.rawQuery("PRAGMA user_version", null).use { it.moveToFirst(); it.getInt(0) }
                    if (ver > SessionStore.SCHEMA_VERSION) bad("La base del archivo es de una versión más nueva del Inspector (esquema v$ver): actualiza el Inspector.")
                    val extras = db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type IN ('trigger','view')", null).use { it.moveToFirst(); it.getInt(0) }
                    if (extras > 0) bad("La base del archivo contiene objetos no permitidos.")
                    if (schema < SessionStore.SCHEMA_VERSION) {
                        db.beginTransaction()
                        try {
                            SessionStore.upgrade(db, schema, SessionStore.SCHEMA_VERSION)
                            db.setTransactionSuccessful()
                        } finally { db.endTransaction() }
                    }
                    oldId = db.rawQuery("SELECT id FROM sessions", null).use { c ->
                        if (c.count != 1 || !c.moveToFirst()) bad("El archivo debe contener exactamente una sesión.")
                        c.getLong(0)
                    }
                } finally { db.close() }
            } catch (e: SQLiteException) {
                bad("La base de datos del archivo está dañada o no se pudo migrar (${e.message?.take(80)}).")
            }

            // 4) Copiar al destino con ids nuevos (una transacción; ATTACH fuera de ella).
            val store = storeFor(pkg)
            val target = try { store.writableDatabase } catch (e: SQLiteException) { bad("No se pudo abrir la base de sesiones de $pkg.") }
            var newId = 0L
            target.execSQL("ATTACH DATABASE ? AS imp", arrayOf<Any>(db0.path))
            try {
                target.beginTransaction()
                try {
                    copyTable(target, "imp", "sessions", oldId, 0)
                    newId = target.rawQuery("SELECT last_insert_rowid()", null).use { it.moveToFirst(); it.getLong(0) }
                    for (t in TABLES.drop(1)) copyTable(target, "imp", t, oldId, newId)
                    target.execSQL(
                        "UPDATE sessions SET imported_from=?, ended_at=COALESCE(ended_at, started_at) WHERE id=?",
                        arrayOf<Any>(sourceName.filter { it >= ' ' && it.code != 127 }.take(120), newId),
                    )
                    target.setTransactionSuccessful()
                } catch (e: SQLiteException) {
                    bad("No se pudo importar la sesión: la base del archivo no es coherente (${e.message?.take(80)}).")
                } finally { target.endTransaction() }
            } finally {
                runCatching { target.execSQL("DETACH DATABASE imp") }
            }

            // 5) Capturas: si fallan se deshace la sesión (nada a medias).
            if (shots.isNotEmpty()) {
                try {
                    val dir = shotsDirFor(pkg, newId).also { it.mkdirs() }
                    for ((name, f) in shots) Files.move(f.toPath(), File(dir, name.substringAfter('/')).toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (e: java.io.IOException) {
                    store.delete(newId)
                    bad("No se pudieron guardar las capturas del archivo.")
                }
            }
            return ImportResult(pkg, newId)
        } finally {
            work.deleteRecursively()
        }
    }
}
