package com.lordmacu.inspector.store

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteStatement
import com.lordmacu.inspector.daemon.PackageGuard
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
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
 * no confiable: se valida entero en una copia temporal (solo lectura salvo la migración) y la base de destino solo se
 * toca al final, con la API de SQLite y sin ATTACH (el ATTACH apagaría el WAL del store vivo).
 */
object SessionArchive {
    const val FORMAT = 1
    private const val MAX_MANIFEST = 1L shl 20
    private const val MAX_SHOT = 64L shl 20
    private const val MAX_ENTRIES = 20_000
    private const val MAX_TOTAL = 512L shl 20
    private const val MAX_RATIO = 100L
    private const val RO = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
    private const val RW = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS

    /** Tablas con `session_id` que viajan (la fase 5 y siguientes la amplían). `sessions` va primero: su fila define el id. */
    val TABLES: List<String> = listOf(
        "sessions", "methods", "threads", "events", "hook_defs", "hooks", "screens", "ui_marks", "obj_refs", "ui_snapshots",
    )

    private val SHOT_RE = Regex("^shots/[0-9]{1,18}\\.png$")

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
                        dst.setTransactionSuccessful()
                    } finally { dst.endTransaction() }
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

    private class Counting(i: InputStream) : FilterInputStream(i) {
        var n = 0L
        override fun read(): Int = super.read().also { if (it >= 0) n++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) n += it }
    }

    private fun bad(msg: String): Nothing = throw ImportException(msg)

    private fun bindFrom(st: SQLiteStatement, idx: Int, c: Cursor, col: Int) {
        when (c.getType(col)) {
            Cursor.FIELD_TYPE_NULL -> st.bindNull(idx)
            Cursor.FIELD_TYPE_INTEGER -> st.bindLong(idx, c.getLong(col))
            Cursor.FIELD_TYPE_FLOAT -> st.bindDouble(idx, c.getDouble(col))
            Cursor.FIELD_TYPE_BLOB -> st.bindBlob(idx, c.getBlob(col))
            else -> st.bindString(idx, c.getString(col))
        }
    }

    /** Copia las filas de la sesión [oldId] con cursor + sentencia compilada; `sessions` devuelve el id nuevo. */
    private fun copyRows(src: SQLiteDatabase, dst: SQLiteDatabase, table: String, oldId: Long, newId: Long, cancelled: () -> Boolean): Long {
        val isSessions = table == "sessions"
        val key = if (isSessions) "id" else "session_id"
        val have = columns(src, "main", table).toSet()
        if (have.isEmpty()) { if (isSessions) bad("El archivo no contiene la tabla de sesiones."); return 0 }
        val cols = columns(dst, "main", table).filter { it in have && it != key }
        val names = if (isSessions) cols else listOf("session_id") + cols
        val off = if (isSessions) 1 else 2
        var id = 0L
        dst.compileStatement("INSERT INTO $table(${names.joinToString(",")}) VALUES(${names.joinToString(",") { "?" }})").use { st ->
            src.rawQuery("SELECT ${cols.joinToString(",")} FROM $table WHERE $key=?", arrayOf("$oldId")).use { c ->
                var n = 0
                while (c.moveToNext()) {
                    if (++n % 1000 == 0 && cancelled()) bad("Importación cancelada.")
                    st.clearBindings()
                    if (!isSessions) st.bindLong(1, newId)
                    for (i in cols.indices) bindFrom(st, i + off, c, i)
                    val r = st.executeInsert()
                    if (isSessions) id = r
                }
            }
        }
        return id
    }

    /**
     * [sourceName] queda en `imported_from`; [shotsDirFor] da la carpeta de capturas de la sesión nueva; [canImport] dice si
     * el paquete admite importar ahora (no mientras graba); [cancelled] se consulta durante la extracción y la copia.
     */
    fun import(
        input: InputStream, expectedPkg: String?, tmpDir: File, storeFor: (String) -> SessionStore,
        shotsDirFor: (String, Long) -> File, sourceName: String = "archivo.inspector", maxBytes: Long = 2L shl 30,
        canImport: (String) -> Boolean = { true }, cancelled: () -> Boolean = { false },
    ): ImportResult {
        tmpDir.mkdirs()
        val work = Files.createTempDirectory(tmpDir.toPath(), "imp").toFile()
        try {
            // 1) Extraer a disco con validación de nombres, tamaños y relación de compresión; nada toca la base de destino.
            val cap = minOf(maxBytes, MAX_TOTAL, work.usableSpace / 2)
            val budget = longArrayOf(cap)
            val raw = Counting(input)
            val shots = HashMap<String, File>()
            var manifestFile: File? = null
            var dbFile: File? = null
            var entries = 0
            fun copy(z: InputStream, dst: File, perEntry: Long, what: String) {
                val buf = ByteArray(64 * 1024)
                var n = 0L
                dst.outputStream().use { o ->
                    while (true) {
                        val r = z.read(buf)
                        if (r < 0) break
                        n += r; budget[0] -= r
                        if (n > perEntry || budget[0] < 0) bad("El archivo es demasiado grande ($what supera el límite permitido).")
                        if ((cap - budget[0]) > MAX_RATIO * raw.n + (1L shl 20)) bad("El archivo está comprimido de forma sospechosa: se rechaza.")
                        if (cancelled()) bad("Importación cancelada.")
                        o.write(buf, 0, r)
                    }
                }
            }
            try {
                ZipInputStream(raw).use { z ->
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
                                File(work, "manifest.json").also { manifestFile = it; copy(z, it, MAX_MANIFEST, "manifest.json") }
                            name == "session.db" && dbFile == null ->
                                File(work, "session.db").also { dbFile = it; copy(z, it, cap, "session.db") }
                            SHOT_RE.matches(name) && name !in shots ->
                                File(work, "shot-" + name.substringAfter('/')).also { shots[name] = it; copy(z, it, MAX_SHOT, name) }
                            else -> bad("El archivo contiene una entrada no permitida o repetida: $name.")
                        }
                    }
                }
            } catch (e: java.util.zip.ZipException) {
                // Android 14+ rechaza él mismo las rutas con `..` o absolutas.
                if (e.message?.contains("path", true) == true) bad("El archivo contiene rutas no permitidas: no es un .inspector válido.")
                bad("El archivo no es un .inspector válido (ZIP dañado).")
            } catch (e: java.io.IOException) {
                bad("No se pudo leer el archivo (¿falta espacio o está dañado?).")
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
            if (!canImport(pkg)) bad("Detén la grabación de $pkg para importar.")

            // 3) Base no confiable: solo lectura para comprobar (quick_check, user_version, lista blanca del esquema).
            val allowedIdx = HashSet<String>()
            SQLiteDatabase.openOrCreateDatabase(File(work, "ref.db"), null).use { r ->
                SessionStore.createSchema(r)
                r.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null).use { c -> while (c.moveToNext()) allowedIdx += c.getString(0) }
            }
            val allowedTables = TABLES.toSet() + setOf("sqlite_sequence", "android_metadata")
            try {
                SQLiteDatabase.openDatabase(db0.path, null, RO).use { db ->
                    if (!db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }) bad("La base de datos del archivo está dañada.")
                    val ver = db.rawQuery("PRAGMA user_version", null).use { it.moveToFirst(); it.getInt(0) }
                    if (ver != schema) bad("La base del archivo no coincide con la versión indicada en su manifest (v$ver frente a v$schema).")
                    db.rawQuery("SELECT type, name, sql FROM sqlite_master", null).use { c ->
                        while (c.moveToNext()) {
                            val type = c.getString(0); val name = c.getString(1)
                            val ok = when (type) {
                                "table" -> name in allowedTables
                                "index" -> c.isNull(2) || name in allowedIdx
                                else -> false
                            }
                            if (!ok) bad("La base del archivo contiene objetos no permitidos ($type $name).")
                        }
                    }
                }
                if (schema < SessionStore.SCHEMA_VERSION) {
                    SQLiteDatabase.openDatabase(db0.path, null, RW).use { db ->
                        db.beginTransaction()
                        try {
                            SessionStore.upgrade(db, schema, SessionStore.SCHEMA_VERSION)
                            db.setTransactionSuccessful()
                        } finally { db.endTransaction() }
                    }
                }
            } catch (e: SQLiteException) {
                bad("La base de datos del archivo está dañada o no se pudo migrar.")
            }

            // 4) Copiar al destino con ids nuevos: cursor + sentencia compilada en una transacción del propio store (sin ATTACH).
            val store = storeFor(pkg)
            val target = try { store.writableDatabase } catch (e: SQLiteException) { bad("No se pudo abrir la base de sesiones de $pkg.") }
            var newId = 0L
            try {
                SQLiteDatabase.openDatabase(db0.path, null, RO).use { src ->
                    val oldId = src.rawQuery("SELECT id FROM sessions", null).use { c ->
                        if (c.count != 1 || !c.moveToFirst()) bad("El archivo debe contener exactamente una sesión.")
                        c.getLong(0)
                    }
                    target.beginTransaction()
                    try {
                        newId = copyRows(src, target, "sessions", oldId, 0, cancelled)
                        for (t in TABLES.drop(1)) copyRows(src, target, t, oldId, newId, cancelled)
                        // La columna `png` viene del archivo: nunca se usa como ruta; se fija a <id>.png.
                        target.execSQL("UPDATE ui_snapshots SET png=id||'.png' WHERE session_id=?", arrayOf<Any>(newId))
                        target.execSQL(
                            "UPDATE sessions SET imported_from=?, ended_at=COALESCE(ended_at, started_at) WHERE id=?",
                            arrayOf<Any>(sourceName.filter { it >= ' ' && it.code != 127 }.take(120), newId),
                        )
                        target.setTransactionSuccessful()
                    } finally { target.endTransaction() }
                }
            } catch (e: ImportException) {
                throw e
            } catch (e: Exception) {
                bad("No se pudo importar la sesión: el contenido del archivo no es coherente.")
            }

            // 5) Capturas: si fallan se deshace la sesión y los PNG ya movidos (nada a medias).
            // shortcut: si el proceso muere entre el commit y el movimiento, la sesión queda sin capturas; aceptable.
            if (shots.isNotEmpty()) {
                val dir = shotsDirFor(pkg, newId)
                try {
                    dir.mkdirs()
                    for ((name, f) in shots) Files.move(f.toPath(), File(dir, name.substringAfter('/')).toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (e: Exception) {
                    dir.deleteRecursively()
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
