package com.lordmacu.inspector.query

import com.lordmacu.inspector.daemon.PackageGuard

sealed interface QueryRequest {
    data class Screen(val pkg: String) : QueryRequest
    data class Ui(val pkg: String) : QueryRequest
    /** Tras la línea siguen [bytes] bytes del mapping.txt. */
    data class MappingPut(val pkg: String, val version: String, val bytes: Long) : QueryRequest
    data class Launch(val pkg: String, val trace: Boolean) : QueryRequest
    /** Tras la línea siguen [bytes] bytes de un `.inspector`. */
    data class ImportArchive(val pkg: String, val bytes: Long, val name: String? = null) : QueryRequest
    data class Sessions(val pkg: String) : QueryRequest
}

/** Una línea de texto por pedido; respuesta `ok <n>\n` + n bytes de JSON, o `err <motivo>\n`. Nunca se ejecuta nada. */
object QueryProtocol {
    const val MAX_MAPPING_BYTES = 200L shl 20
    const val MAX_IMPORT_BYTES = 2L shl 30
    const val MAX_LINE = 512
    // la versión viaja codificada con %XX (un versionName puede llevar espacios o '+'); aquí se decodifica
    private val VERSION_TOKEN = Regex("^[A-Za-z0-9._+%-]{1,400}$")

    private fun decodeVersion(t: String, max: Int = 64): String? {
        if (!VERSION_TOKEN.matches(t)) return null
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < t.length) {
            if (t[i] == '%') {
                val h = t.substring(i + 1, minOf(i + 3, t.length))
                // exactamente dos dígitos hexadecimales: toIntOrNull(16) aceptaría "-1" o "+1"
                if (h.length != 2 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val b = h.toInt(16)
                out.write(b); i += 3
            } else { out.write(t[i].code); i++ }
        }
        val v = out.toString(Charsets.UTF_8)
        return v.takeIf { it.length in 1..max && it.none { c -> c < ' ' || c.code == 127 } }
    }

    fun parse(line: String): QueryRequest? {
        val p = line.trim().split(' ')
        val pkg = p.getOrNull(1)?.takeIf { PackageGuard.isValidName(it) } ?: return null
        return when {
            p[0] == "screen" && p.size == 2 -> QueryRequest.Screen(pkg)
            p[0] == "ui" && p.size == 2 -> QueryRequest.Ui(pkg)
            p[0] == "launch" && p.size == 3 && (p[2] == "0" || p[2] == "1") -> QueryRequest.Launch(pkg, p[2] == "1")
            p[0] == "mapping" && p.size == 4 -> {
                val v = decodeVersion(p[2])
                val n = p[3].toLongOrNull()
                if (v == null || n == null || n <= 0 || n > MAX_MAPPING_BYTES) null else QueryRequest.MappingPut(pkg, v, n)
            }
            p[0] == "sessions" && p.size == 2 -> QueryRequest.Sessions(pkg)
            p[0] == "import" && p.size in 3..4 -> {
                val n = p[2].toLongOrNull()
                val name = p.getOrNull(3)?.let { decodeVersion(it, 120) ?: return null }
                if (n == null || n <= 0 || n > MAX_IMPORT_BYTES) null else QueryRequest.ImportArchive(pkg, n, name)
            }
            else -> null
        }
    }

    fun ok(json: ByteArray): ByteArray = "ok ${json.size}\n".toByteArray() + json

    fun err(msg: String): ByteArray = "err ${msg.replace('\n', ' ').replace('\r', ' ')}\n".toByteArray()
}
