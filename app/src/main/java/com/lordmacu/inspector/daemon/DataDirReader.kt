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

    fun read(f: File, offset: Long, len: Int): Chunk {
        require(f.isFile) { "no es un archivo" }
        RandomAccessFile(f, "r").use { raf ->
            val total = raf.length()
            val n = if (offset >= total) 0 else minOf(len.coerceIn(0, MAX_LEN).toLong(), total - offset).toInt()
            val buf = ByteArray(n)
            if (n > 0) { raf.seek(offset); raf.readFully(buf) }
            return Chunk(total, buf)
        }
    }

    /** `{"files":[...]}` con los XML de shared_prefs/, o `{"name":..,"values":{..}}` con el archivo parseado. */
    fun prefs(dataDir: File, pkg: String, name: String?): String {
        val dir = File(dataDir, "shared_prefs")
        if (name == null) {
            val names = dir.list()?.filter { it.endsWith(".xml") }?.map { it.removeSuffix(".xml") }?.sorted().orEmpty()
            return "{\"files\":" + names.joinToString(",", "[", "]") { Json.quote(it) } + "}"
        }
        val n = name.removeSuffix(".xml")
        if (!PREFS_NAME.matches(n)) throw IllegalArgumentException("nombre de prefs inválido")
        val f = resolve(dataDir, pkg, "shared_prefs/$n.xml") ?: throw IllegalArgumentException("ruta fuera del data dir")
        if (!f.isFile) throw IllegalArgumentException("no existe shared_prefs/$n.xml")
        if (f.length() > MAX_PREFS_BYTES) throw IllegalArgumentException("prefs demasiado grande")
        return "{\"name\":${Json.quote(n)},\"values\":${prefsXmlToJson(f.readText())}}"
    }

    /** `<map>` de SharedPreferences → objeto JSON; `<set>` → arreglo. Rechaza DOCTYPE/ENTITY (XXE: el daemon es root). */
    fun prefsXmlToJson(xml: String): String {
        require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true)) { "XML con DOCTYPE no admitido" }
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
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
                "float", "double" -> v.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { v } ?: Json.quote(v)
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
}
