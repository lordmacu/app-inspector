package com.lordmacu.inspector.query

import com.lordmacu.inspector.daemon.PackageGuard

sealed interface QueryRequest {
    data class Screen(val pkg: String) : QueryRequest
    data class Ui(val pkg: String) : QueryRequest
    /** Tras la línea siguen [bytes] bytes del mapping.txt. */
    data class MappingPut(val pkg: String, val version: String, val bytes: Long) : QueryRequest
    data class Launch(val pkg: String, val trace: Boolean) : QueryRequest
}

/** Una línea de texto por pedido; respuesta `ok <n>\n` + n bytes de JSON, o `err <motivo>\n`. Nunca se ejecuta nada. */
object QueryProtocol {
    const val MAX_MAPPING_BYTES = 200L shl 20
    const val MAX_LINE = 512
    private val VERSION = Regex("^[A-Za-z0-9._+-]{1,64}$")

    fun parse(line: String): QueryRequest? {
        val p = line.trim().split(' ')
        val pkg = p.getOrNull(1)?.takeIf { PackageGuard.isValidName(it) } ?: return null
        return when {
            p[0] == "screen" && p.size == 2 -> QueryRequest.Screen(pkg)
            p[0] == "ui" && p.size == 2 -> QueryRequest.Ui(pkg)
            p[0] == "launch" && p.size == 3 && (p[2] == "0" || p[2] == "1") -> QueryRequest.Launch(pkg, p[2] == "1")
            p[0] == "mapping" && p.size == 4 && VERSION.matches(p[2]) -> {
                val n = p[3].toLongOrNull()
                if (n == null || n <= 0 || n > MAX_MAPPING_BYTES) null else QueryRequest.MappingPut(pkg, p[2], n)
            }
            else -> null
        }
    }

    fun ok(json: ByteArray): ByteArray = "ok ${json.size}\n".toByteArray() + json

    fun err(msg: String): ByteArray = "err ${msg.replace('\n', ' ').replace('\r', ' ')}\n".toByteArray()
}
