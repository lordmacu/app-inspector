package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.net.HttpExchange
import java.io.ByteArrayOutputStream

/** Arma la respuesta HTTP/1.1 completa que el agente sirve: `Content-Length` exacto y `Connection: close`, cuerpo plano. */
object HttpResponseBuilder {
    const val MAX_BODY = 4 * 1024 * 1024
    private val dropped = setOf("content-length", "transfer-encoding", "content-encoding", "connection")

    fun build(status: Int, reason: String?, headers: List<Pair<String, String>>, body: ByteArray): ByteArray {
        require(status in 100..999) { "estado HTTP inválido: $status" }
        require(body.size <= MAX_BODY) { "el cuerpo supera los 4 MiB (${body.size} bytes)" }
        val text = reason ?: reasonOf(status)
        require(!text.hasLineBreak()) { "la frase de estado no admite saltos de línea" }
        val sb = StringBuilder("HTTP/1.1 $status $text\r\n")
        for ((n, v) in headers) {
            require(n.isNotEmpty() && !n.hasLineBreak() && !n.contains(':') && !n.contains(' ') && !v.hasLineBreak()) {
                "cabecera inválida: $n"
            }
            if (n.lowercase() !in dropped) sb.append(n).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\nConnection: close\r\n\r\n")
        return ByteArrayOutputStream(sb.length + body.size).apply {
            write(sb.toString().toByteArray(Charsets.ISO_8859_1)); write(body)
        }.toByteArray()
    }

    /** "Editar el cuerpo real": el cuerpo del intercambio ya viene decodificado; sin `Content-Encoding` ni longitudes. */
    fun fromExchange(x: HttpExchange): NetRuleSpec = NetRuleSpec(
        method = x.method, pattern = x.url, status = x.status,
        headers = x.respHeaders.filter { it.first.lowercase() !in dropped }, body = x.respBody,
    )

    private fun String.hasLineBreak() = indexOf('\r') >= 0 || indexOf('\n') >= 0

    private fun reasonOf(s: Int) = when (s) {
        200 -> "OK"; 201 -> "Created"; 202 -> "Accepted"; 204 -> "No Content"; 301 -> "Moved Permanently"
        302 -> "Found"; 304 -> "Not Modified"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 409 -> "Conflict"; 429 -> "Too Many Requests"; 500 -> "Internal Server Error"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"; else -> "Status"
    }
}
