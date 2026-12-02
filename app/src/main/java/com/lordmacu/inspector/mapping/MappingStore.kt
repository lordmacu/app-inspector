package com.lordmacu.inspector.mapping

import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

data class MappingInfo(val version: String, val classes: Int, val date: Long)

/** `root/<pkg>/<versión>.txt` (+ `.n` con el número de clases). Caché en memoria de dos mappings (la burbuja y una consulta de la PC). */
class MappingStore(private val root: File) {
    // clave -> (sello del archivo, mapping); LRU de 2 entradas, acceso bajo [lock]
    private val cache = object : LinkedHashMap<String, Pair<Long, Deobfuscator>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Deobfuscator>>) = size > CACHE_SIZE
    }

    // un candado por carpeta raíz, compartido entre instancias (el .tmp es común)
    private val lock = LOCKS.getOrPut(root.absoluteFile.normalize().path) { Any() }

    private fun file(pkg: String, version: String, ext: String) = File(File(root, enc(pkg)), enc(version) + ext)

    /** Guarda y valida el mapping; [IllegalArgumentException] si pasa de [maxBytes], no trae clases o no cabe en memoria. Devuelve las clases. */
    fun save(pkg: String, version: String, input: InputStream, maxBytes: Long = 200L shl 20): Int = synchronized(lock) {
        val dest = file(pkg, version, ".txt")
        dest.parentFile.mkdirs()
        val tmp = file(pkg, version, ".tmp"); val tmpN = file(pkg, version, ".n.tmp")
        try {
            var total = 0L
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    total += n
                    require(total <= maxBytes) { "el mapping pasa de $maxBytes bytes" }
                    out.write(buf, 0, n)
                }
            }
            val map = tmp.bufferedReader().use { R8Mapping.parse(it) }
            require(map.classCount > 0) { "el archivo no parece un mapping.txt de R8 (sin clases)" }
            tmpN.writeText(map.classCount.toString())
            move(tmpN, file(pkg, version, ".n")) // primero .n: info() lista por .txt
            move(tmp, dest)
            cache[key(pkg, version)] = stamp(dest) to Deobfuscator(map)
            map.classCount
        } finally { tmp.delete(); tmpN.delete() }
    }

    fun get(pkg: String, version: String): Deobfuscator? = synchronized(lock) {
        val f = file(pkg, version, ".txt")
        if (!f.isFile) return null
        val k = key(pkg, version)
        cache[k]?.takeIf { it.first == stamp(f) }?.let { return it.second }
        val d = Deobfuscator(f.bufferedReader().use { R8Mapping.parse(it) })
        cache[k] = stamp(f) to d
        d
    }

    fun info(pkg: String): List<MappingInfo> =
        File(root, enc(pkg)).listFiles { f -> f.name.endsWith(".txt") }.orEmpty().map {
            val v = it.name.removeSuffix(".txt")
            MappingInfo(dec(v), File(it.parentFile, "$v.n").takeIf { n -> n.isFile }?.readText()?.trim()?.toIntOrNull() ?: -1, it.lastModified())
        }.sortedByDescending { it.date }

    private fun key(pkg: String, version: String) = enc(pkg) + "/" + enc(version)
    private fun stamp(f: File) = f.lastModified() * 31 + f.length()

    private fun move(from: File, to: File) {
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    private companion object {
        val LOCKS = ConcurrentHashMap<String, Any>()
        const val CACHE_SIZE = 2

        /** Reversible y sin colisiones (`a/b` ≠ `a_b`): se conservan `[A-Za-z0-9-]` y `.` (no al inicio); el resto, `_HH` por byte UTF-8. */
        fun enc(s: String): String {
            require(s.isNotEmpty()) { "el nombre no puede estar vacío" }
            val sb = StringBuilder()
            for ((i, b) in s.toByteArray(Charsets.UTF_8).withIndex()) {
                val c = (b.toInt() and 0xff).toChar()
                if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || (c == '.' && i > 0)) sb.append(c)
                else sb.append('_').append("%02X".format(b.toInt() and 0xff))
            }
            return sb.toString()
        }

        fun dec(s: String): String {
            val out = java.io.ByteArrayOutputStream(); var i = 0
            while (i < s.length) {
                if (s[i] == '_' && i + 2 < s.length) { out.write(s.substring(i + 1, i + 3).toInt(16)); i += 3 }
                else { out.write(s[i].code); i++ }
            }
            return out.toString(Charsets.UTF_8)
        }
    }
}
