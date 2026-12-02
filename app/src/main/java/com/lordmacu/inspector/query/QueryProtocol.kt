package com.lordmacu.inspector.query

import com.lordmacu.inspector.daemon.PackageGuard

sealed interface QueryRequest {
    data class Screen(val pkg: String) : QueryRequest
    data class Ui(val pkg: String) : QueryRequest
    data class Snapshot(val pkg: String) : QueryRequest
    data class Shot(val pkg: String, val id: Long) : QueryRequest
    /** Tras la línea siguen [bytes] bytes del mapping.txt. */
    data class MappingPut(val pkg: String, val version: String, val bytes: Long) : QueryRequest
    data class Launch(val pkg: String, val trace: Boolean) : QueryRequest
    /** [session] null = la viva (o la última guardada). */
    data class Exceptions(val pkg: String, val session: Long?) : QueryRequest
    data class Sessions(val pkg: String) : QueryRequest
    /** Seguir un objeto: por [hash] (con signo) o por el primer retorno de [method] (`Clase.método`). [session] null = live. */
    data class Follow(val pkg: String, val session: Long?, val hash: Int?, val method: String?) : QueryRequest
}

/** Una línea de texto por pedido; respuesta `ok <n>\n` + n bytes de JSON, o `err <motivo>\n`. Nunca se ejecuta nada. */
object QueryProtocol {
    const val MAX_MAPPING_BYTES = 200L shl 20
    const val MAX_LINE = 512
    // la versión viaja codificada con %XX (un versionName puede llevar espacios o '+'); aquí se decodifica
    private val VERSION_TOKEN = Regex("^[A-Za-z0-9._+%-]{1,200}$")

    private val METHOD_TOKEN = Regex("^[A-Za-z0-9_.$]{1,200}$")

    private fun decodeVersion(t: String): String? {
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
        return v.takeIf { it.length in 1..64 && it.none { c -> c < ' ' || c.code == 127 } }
    }

    fun parse(line: String): QueryRequest? {
        val p = line.trim().split(' ')
        val pkg = p.getOrNull(1)?.takeIf { PackageGuard.isValidName(it) } ?: return null
        return when {
            p[0] == "screen" && p.size == 2 -> QueryRequest.Screen(pkg)
            p[0] == "ui" && p.size == 2 -> QueryRequest.Ui(pkg)
            p[0] == "snapshot" && p.size == 2 -> QueryRequest.Snapshot(pkg)
            p[0] == "shot" && p.size == 3 -> p[2].toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Shot(pkg, it) }
            p[0] == "launch" && p.size == 3 && (p[2] == "0" || p[2] == "1") -> QueryRequest.Launch(pkg, p[2] == "1")
            p[0] == "exceptions" && p.size == 3 && (p[2] == "live" || p[2].toLongOrNull()?.let { it > 0 } == true) ->
                QueryRequest.Exceptions(pkg, p[2].toLongOrNull())
            p[0] == "follow" && p.size >= 4 && (p[2] == "live" || p[2].toLongOrNull()?.let { it > 0 } == true) -> when {
                p.size == 4 -> p[3].toIntOrNull()?.let { QueryRequest.Follow(pkg, p[2].toLongOrNull(), it, null) }
                p.size == 6 && p[3] == "--method" && p[5] == "--ret" && METHOD_TOKEN.matches(p[4]) -> QueryRequest.Follow(pkg, p[2].toLongOrNull(), null, p[4])
                else -> null
            }
            p[0] == "mapping" && p.size == 4 -> {
                val v = decodeVersion(p[2])
                val n = p[3].toLongOrNull()
                if (v == null || n == null || n <= 0 || n > MAX_MAPPING_BYTES) null else QueryRequest.MappingPut(pkg, v, n)
            }
            p[0] == "sessions" && p.size == 2 -> QueryRequest.Sessions(pkg)
            else -> null
        }
    }

    fun ok(json: ByteArray): ByteArray = "ok ${json.size}\n".toByteArray() + json

    fun err(msg: String): ByteArray = "err ${msg.replace('\n', ' ').replace('\r', ' ')}\n".toByteArray()
}
