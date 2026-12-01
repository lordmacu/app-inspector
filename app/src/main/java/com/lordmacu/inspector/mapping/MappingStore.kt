package com.lordmacu.inspector.mapping

import java.io.File
import java.io.InputStream

data class MappingInfo(val version: String, val classes: Int, val date: Long)

/** `root/<pkg>/<versión>.txt` (+ `.n` con el número de clases). Caché en memoria de una sola app. */
class MappingStore(private val root: File) {
    private var cachedKey: String? = null
    private var cached: Deobfuscator? = null

    private fun safe(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.startsWith(".")) "_$it" else it }

    /** Guarda y valida el mapping; [IllegalArgumentException] si pasa de [maxBytes] o no trae clases. Devuelve las clases. */
    @Synchronized
    fun save(pkg: String, version: String, input: InputStream, maxBytes: Long = 200L shl 20): Int {
        val dir = File(root, safe(pkg)).also { it.mkdirs() }
        val v = safe(version)
        val tmp = File(dir, "$v.tmp")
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
            val dest = File(dir, "$v.txt")
            dest.delete()
            check(tmp.renameTo(dest)) { "no se pudo guardar el mapping" }
            File(dir, "$v.n").writeText(map.classCount.toString())
            cachedKey = "${safe(pkg)}/$v"; cached = Deobfuscator(map)
            return map.classCount
        } finally { tmp.delete() }
    }

    @Synchronized
    fun get(pkg: String, version: String): Deobfuscator? {
        val key = "${safe(pkg)}/${safe(version)}"
        if (key == cachedKey) return cached
        val f = File(File(root, safe(pkg)), "${safe(version)}.txt")
        if (!f.isFile) return null
        val d = Deobfuscator(f.bufferedReader().use { R8Mapping.parse(it) })
        cachedKey = key; cached = d
        return d
    }

    fun info(pkg: String): List<MappingInfo> =
        File(root, safe(pkg)).listFiles { f -> f.name.endsWith(".txt") }.orEmpty().map {
            val v = it.name.removeSuffix(".txt")
            MappingInfo(v, File(it.parentFile, "$v.n").takeIf { n -> n.isFile }?.readText()?.trim()?.toIntOrNull() ?: -1, it.lastModified())
        }.sortedByDescending { it.date }
}
