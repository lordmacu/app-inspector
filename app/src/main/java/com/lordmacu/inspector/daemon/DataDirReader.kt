package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.util.Json
import java.io.File
import java.io.RandomAccessFile

/** Lectura de solo lectura del data dir de UNA app (la corre el daemon, que es root): nada fuera de ese directorio. */
object DataDirReader {
    const val MAX_LEN = 65536
    private const val MAX_PREFS_BYTES = 2L shl 20
    private val PREFS_NAME = Regex("^[A-Za-z0-9_.-]{1,200}$")

    class Chunk(val total: Long, val bytes: ByteArray)

    /**
     * [rel] relativa al data dir (o absoluta con su prefijo `/data/data/<pkg>/` o `/data/user/N/<pkg>/`). null = rechazada:
     * `..`, NUL, absoluta fuera, o un symlink que sale (se compara la ruta canónica real contra la del data dir).
     */
    fun resolve(dataDir: File, pkg: String, rel: String): File? {
        var r = rel
        for (p in listOf("/data/data/$pkg/", "/data/user/0/$pkg/", dataDir.path.trimEnd('/') + "/")) if (r.startsWith(p)) { r = r.removePrefix(p); break }
        if (r.isEmpty() || r.startsWith("/") || '\u0000' in r || r.split('/').any { it == ".." }) return null
        val base = runCatching { dataDir.toPath().toRealPath().toFile() }.getOrNull() ?: return null
        val f = runCatching { File(base, r).toPath().toRealPath().toFile() }.getOrNull() ?: return null  // resuelve symlinks; no existe = null
        return f.takeIf { it.toPath().startsWith(base.toPath()) && it != base }
    }

    /** Archivo abierto y ya validado (regular, dentro del data dir); [pread] lee sin volver a resolver ningún nombre. */
    internal interface Opened : AutoCloseable { val total: Long; fun pread(off: Long, n: Int): ByteArray }

    private class NioOpened(private val ch: java.nio.channels.FileChannel) : Opened {
        override val total get() = ch.size()
        override fun pread(off: Long, n: Int): ByteArray {
            val buf = java.nio.ByteBuffer.allocate(n); var pos = off
            while (buf.hasRemaining()) { val r = ch.read(buf, pos); if (r < 0) break; pos += r }
            return buf.array().copyOf(buf.position())
        }
        override fun close() = ch.close()
    }

    /** Teléfono: open con O_NOFOLLOW|O_NONBLOCK, fstat regular y readlink de /proc/self/fd/N contra el data dir real (sobre el FD, no el nombre). */
    private class FdOpened(private val fd: java.io.FileDescriptor, override val total: Long) : Opened {
        override fun pread(off: Long, n: Int): ByteArray {
            val buf = ByteArray(n); var got = 0
            while (got < n) { val r = android.system.Os.pread(fd, buf, got, n - got, off + got); if (r <= 0) break; got += r }
            return buf.copyOf(got)
        }
        override fun close() = android.system.Os.close(fd)
    }

    private fun openAndroid(file: java.nio.file.Path, base: java.nio.file.Path): Opened {
        val fd = android.system.Os.open(file.toString(),
            android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or android.system.OsConstants.O_NONBLOCK or android.system.OsConstants.O_CLOEXEC, 0)
        try {
            val st = android.system.Os.fstat(fd)
            require(android.system.OsConstants.S_ISREG(st.st_mode)) { "no-file" }
            val pfd = android.os.ParcelFileDescriptor.dup(fd)
            val real = try { java.nio.file.Paths.get(android.system.Os.readlink("/proc/self/fd/${pfd.fd}")) } finally { pfd.close() }
            require(real.startsWith(base)) { "no-file" }
            return FdOpened(fd, st.st_size)
        } catch (e: Throwable) { runCatching { android.system.Os.close(fd) }; throw e }
    }

    /**
     * Abre [rel] sin volver a resolverlo por nombre después de validarlo: sin symlinks en NINGÚN componente (O_NOFOLLOW en el
     * último y chequeo componente a componente), solo archivo regular, y en el teléfono contención verificada sobre el FD.
     * [beforeOpen]: solo para tests (simula al app cambiando el árbol entre el chequeo y el open).
     */
    internal fun open(dataDir: File, pkg: String, rel: String, beforeOpen: () -> Unit = {}): Opened {
        val bad = { IllegalArgumentException("no-file") }
        val file = resolve(dataDir, pkg, rel) ?: throw bad()
        val base = dataDir.toPath().toRealPath()
        beforeOpen()
        var cur = base
        val parts = base.relativize(file.toPath()).toList()
        for ((i, c) in parts.withIndex()) {
            cur = cur.resolve(c)
            val a = try { java.nio.file.Files.readAttributes(cur, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS) } catch (e: java.io.IOException) { throw bad() }
            if (a.isSymbolicLink || (i < parts.size - 1 && !a.isDirectory) || (i == parts.size - 1 && !a.isRegularFile)) throw bad()
        }
        return try {
            if (android.os.Build.VERSION.SDK_INT > 0) openAndroid(cur, base)
            else NioOpened(java.nio.channels.FileChannel.open(cur, java.nio.file.StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        } catch (e: IllegalArgumentException) { throw e } catch (e: Exception) { throw bad() }
    }

    fun readFile(dataDir: File, pkg: String, rel: String, offset: Long, len: Int, beforeOpen: () -> Unit = {}): Chunk =
        open(dataDir, pkg, rel, beforeOpen).use { o ->
            val total = o.total
            val n = if (offset >= total) 0 else minOf(len.coerceIn(0, MAX_LEN).toLong(), total - offset).toInt()
            Chunk(total, if (n > 0) o.pread(offset, n) else ByteArray(0))
        }

    /** Bytes del archivo entero (≤ [max]) por la misma vía segura. */
    private fun readAllBytes(dataDir: File, pkg: String, rel: String, max: Int): ByteArray =
        open(dataDir, pkg, rel).use { o ->
            require(o.total <= max) { "demasiado grande" }
            o.pread(0, o.total.toInt())
        }

    /** `{"files":[...]}` con los XML de shared_prefs/, o `{"name":..,"values":{..}}` con el archivo parseado. */
    fun prefs(dataDir: File, pkg: String, name: String?): String {
        val dir = File(dataDir, "shared_prefs")
        if (name == null) {
            // shortcut: chequeo y list() no son atómicos (a lo sumo filtra nombres .xml, nunca contenido); si importa, listar sobre un FD O_DIRECTORY|O_NOFOLLOW.
            val real = runCatching { java.nio.file.Files.readAttributes(dir.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS) }.getOrNull()
            if (real == null || !real.isDirectory) return "{\"files\":[]}"  // symlink (isDirectory=false sin seguirlo) o no existe
            val names = dir.list()?.filter { it.endsWith(".xml") }?.map { it.removeSuffix(".xml") }?.sorted().orEmpty()
            return "{\"files\":" + names.joinToString(",", "[", "]") { Json.quote(it) } + "}"
        }
        val n = name.removeSuffix(".xml")
        if (!PREFS_NAME.matches(n)) throw IllegalArgumentException("nombre de prefs inválido")
        val raw = readAllBytes(dataDir, pkg, "shared_prefs/$n.xml", MAX_PREFS_BYTES.toInt())
        // Muchas apps guardan blobs cifrados con nombre .xml (EncryptedSharedPreferences y similares): no son XML.
        // En vez de "err xml-invalido" opaco, devolver un descriptor con el tamaño y un preview hex (léelo entero con read-file/inspector_file).
        if (raw.any { it == 0.toByte() }) return binaryPrefsJson(n, raw)  // un NUL = binario seguro, ni se intenta parsear
        val xml = String(raw, Charsets.UTF_8)
        return try { "{\"name\":${Json.quote(n)},\"values\":${prefsXmlToJson(xml)}}" }
            catch (e: org.xml.sax.SAXException) { binaryPrefsJson(n, raw) }  // no parsea como XML: tratarlo como blob
    }

    /** Descriptor de un prefs no-XML (blob cifrado, etc.): `{name, kind:"binario", bytes, hexPreview}` (primeros 64 B en hex). */
    private fun binaryPrefsJson(name: String, raw: ByteArray): String {
        val prev = raw.take(64).joinToString("") { "%02x".format(it) }
        return "{\"name\":${Json.quote(name)},\"kind\":\"binario\",\"bytes\":${raw.size},\"hexPreview\":${Json.quote(prev)}}"
    }

    /** `<map>` de SharedPreferences → objeto JSON; `<set>` → arreglo. Rechaza DOCTYPE/ENTITY (XXE: el daemon es root). */
    fun prefsXmlToJson(xml: String): String {
        require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true)) { "XML con DOCTYPE no admitido" }
        val f = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        // defensa en profundidad (algunas features no existen en Android: el precheck de arriba sigue valiendo)
        for ((k, v) in listOf("http://apache.org/xml/features/disallow-doctype-decl" to true, javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING to true,
            "http://xml.org/sax/features/external-general-entities" to false, "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false)) runCatching { f.setFeature(k, v) }
        runCatching { f.isXIncludeAware = false; f.isExpandEntityReferences = false }
        val doc = f.newDocumentBuilder()
            .parse(org.xml.sax.InputSource(java.io.StringReader(xml)))
        val kids = doc.documentElement.childNodes
        val out = ArrayList<String>()
        for (i in 0 until kids.length) {
            val e = kids.item(i) as? org.w3c.dom.Element ?: continue
            val k = Json.quote(e.getAttribute("name"))
            val v = e.getAttribute("value")
            val json = when (e.tagName) {
                "string" -> Json.quote(e.textContent)
                "int", "long" -> v.toLongOrNull()?.toString() ?: Json.quote(v)
                // nunca el texto crudo (".5", "1d", "+1", "0x1p3" no son JSON): el valor ya parseado
                "float" -> v.toFloatOrNull()?.takeIf { it.isFinite() }?.toString() ?: Json.quote(v)
                "double" -> v.toDoubleOrNull()?.takeIf { it.isFinite() }?.toString() ?: Json.quote(v)
                "boolean" -> if (v == "true") "true" else "false"
                "set" -> (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? org.w3c.dom.Element }
                    .joinToString(",", "[", "]") { Json.quote(it.textContent) }
                else -> Json.quote(e.textContent)
            }
            out += "$k:$json"
        }
        return out.joinToString(",", "{", "}")
    }

    fun hexToString(h: String): String? =
        if (h.isEmpty() || h.length % 2 != 0 || !h.all { it in '0'..'9' || it in 'a'..'f' }) null
        else String(ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, Charsets.UTF_8)

    fun stringToHex(s: String): String = s.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    /** enc = text | hex | base64 (base64 sin saltos). */
    fun encode(b: ByteArray, enc: String): String = when (enc) {
        "hex" -> b.joinToString("") { "%02x".format(it) }
        "base64" -> java.util.Base64.getEncoder().encodeToString(b)
        else -> String(b, Charsets.UTF_8)
    }

    private const val SQL_CELL_CAP = 2000
    private const val SQL_DB_CAP = 256L * 1024 * 1024

    /**
     * Corre [sql] de SOLO LECTURA sobre la BD [rel] del data dir con el SQLite de Android (el daemon tiene framework por app_process).
     * NO abre la BD del app en sitio: copia la BD y su `-wal` por [open] (la misma vía sin symlinks/TOCTOU que [readFile]) a un
     * archivo privado en [tmpDir] y consulta la copia; así no crea `-shm`/`-wal` en el data dir del app y ve también lo aún no
     * checkpointeado. La copia se abre RW solo para que SQLite aplique el `-wal`; `query_only` impide que [sql] escriba.
     * Copia best-effort: con el app escribiendo a la vez, un `-wal` a medio escribir se descarta por checksum.
     * Devuelve JSON {columns, rows (máx. [maxRows]), rowCount, truncated}; texto largo recortado y BLOB como {blob,hex}.
     * Lanza IllegalArgumentException (ruta / tamaño) o una SQLiteException (SQL inválido o escritura), que el llamador traduce a `err`.
     */
    fun sqliteQuery(dataDir: File, pkg: String, rel: String, sql: String, maxRows: Int, tmpDir: File,
                    // solo tests: Robolectric en Windows no tiene /proc/self/fd para [open] (cubierto en DataDirReaderTest)
                    copier: (String, File) -> Unit = { r, dst -> copyOut(dataDir, pkg, r, dst) }): String {
        tmpDir.mkdirs()
        val copy = File.createTempFile("sq-", ".db", tmpDir).also { ownerOnly(it) }
        try {
            copier(rel, copy)
            runCatching { File(copy.path + "-wal").also { ownerOnly(it) }.let { copier("$rel-wal", it) } }  // sin -wal: BD en rollback o ya checkpointeada
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(copy.path, null,
                // NO_LOCALIZED_COLLATORS: en RW Android crearía android_metadata y ensuciaría sqlite_master de la copia
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            try {
                db.execSQL("PRAGMA query_only=1")
                return runQuery(db, sql, maxRows)
            } finally { db.close() }
        } finally { for (s in listOf("", "-wal", "-shm", "-journal")) File(copy.path + s).delete() }
    }

    /** Copia [rel] a [dst] por [open] (validado sobre el FD), en trozos de 1 MiB; tope [SQL_DB_CAP]. */
    private fun copyOut(dataDir: File, pkg: String, rel: String, dst: File) = open(dataDir, pkg, rel).use { o ->
        require(o.total <= SQL_DB_CAP) { "BD demasiado grande (${o.total} B > ${SQL_DB_CAP} B)" }
        java.io.FileOutputStream(dst).use { out ->
            var off = 0L
            while (off < o.total) { val b = o.pread(off, 1 shl 20); if (b.isEmpty()) break; out.write(b); off += b.size }
        }
    }

    /** La copia contiene datos privados del app: solo el dueño (root) la lee, aunque [tmpDir] sea world-readable. */
    private fun ownerOnly(f: File) {
        if (!f.exists()) f.createNewFile()
        f.setReadable(false, false); f.setWritable(false, false); f.setReadable(true, true); f.setWritable(true, true)
    }

    private fun runQuery(db: android.database.sqlite.SQLiteDatabase, sql: String, maxRows: Int): String =
        db.rawQuery(sql, null).use { c ->
            val cols = c.columnNames
            val sb = StringBuilder(256).append("{\"columns\":[")
            cols.forEachIndexed { i, name -> if (i > 0) sb.append(','); sb.append(Json.quote(name)) }
            sb.append("],\"rows\":[")
            var n = 0; var truncated = false
            while (c.moveToNext()) {
                if (n >= maxRows) { truncated = true; break }
                if (n > 0) sb.append(',')
                sb.append('[')
                for (i in cols.indices) { if (i > 0) sb.append(','); sb.append(cell(c, i)) }
                sb.append(']'); n++
            }
            sb.append("],\"rowCount\":").append(n).append(",\"truncated\":").append(truncated).append('}').toString()
        }

    private fun cell(c: android.database.Cursor, i: Int): String = when (c.getType(i)) {
        android.database.Cursor.FIELD_TYPE_NULL -> "null"
        android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i).toString()
        android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i).let { if (it.isFinite()) it.toString() else "null" }
        android.database.Cursor.FIELD_TYPE_BLOB -> c.getBlob(i).let { b -> "{\"blob\":${b.size},\"hex\":" + Json.quote(b.take(16).joinToString("") { "%02x".format(it) } + if (b.size > 16) "…" else "") + "}" }
        else -> c.getString(i).let { s -> Json.quote(if (s.length > SQL_CELL_CAP) s.take(SQL_CELL_CAP) + "…" else s) }
    }
}
