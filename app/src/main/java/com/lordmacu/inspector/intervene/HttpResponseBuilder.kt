package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.net.HttpExchange
import java.io.ByteArrayOutputStream

/** Arma la respuesta HTTP/1.1 completa que el agente sirve: `Content-Length` exacto y `Connection: close`, cuerpo plano. */
object HttpResponseBuilder {
    /** Tope de la respuesta ENTERA (línea de estado + cabeceras + cuerpo): es el `len <= 4 MiB` de parseIvCmd. */
    const val MAX_RESPONSE = 4 * 1024 * 1024
    private val dropped = setOf("content-length", "transfer-encoding", "content-encoding", "connection")
    private const val TCHARS = "!#\$%&'*+-.^_`|~"

    fun build(status: Int, reason: String?, headers: List<Pair<String, String>>, body: ByteArray): ByteArray {
        require(status in 200..599) { "estado HTTP inválido: $status (se admite 200 a 599)" }
        val text = reason ?: reasonOf(status)
        require(text.all { it.code in 0x20..0xFF && it.code != 0x7F }) { "la frase de estado tiene caracteres inválidos" }
        val sb = StringBuilder("HTTP/1.1 $status $text\r\n")
        for ((n, v) in headers) {
            require(n.isNotEmpty() && n.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in TCHARS }) { "nombre de cabecera inválido: $n" }
            require(v.all { it == '\t' || (it.code in 0x20..0xFF && it.code != 0x7F) }) { "valor inválido en la cabecera $n (solo Latin-1 sin control)" }
            if (n.lowercase() !in dropped) sb.append(n).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.size).append("\r\nConnection: close\r\n\r\n")
        val head = sb.toString().toByteArray(Charsets.ISO_8859_1)
        require(head.size.toLong() + body.size <= MAX_RESPONSE) { "la respuesta supera los 4 MiB (${head.size.toLong() + body.size} bytes)" }
        return ByteArrayOutputStream(head.size + body.size).apply { write(head); write(body) }.toByteArray()
    }

    /**
     * "Editar el cuerpo real": el cuerpo del intercambio ya viene decodificado; sin `Content-Encoding`, longitudes ni
     * pseudo-cabeceras de h2 (`:status`...). Un intercambio truncado no se puede editar (la regla serviría un cuerpo cortado).
     */
    fun fromExchange(x: HttpExchange): NetRuleSpec {
        require(!x.truncated) { "el intercambio está truncado: no se puede editar la respuesta real" }
        return NetRuleSpec(
            method = x.method, pattern = patternFor(x.url), status = x.status,
            headers = x.respHeaders.filter { !it.first.startsWith(":") && it.first.lowercase() !in dropped }, body = x.respBody,
        )
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    /**
     * La URL tal cual si cabe en el tope del patrón; si no, se descarta la query y luego segmentos de ruta (siempre en una `/`)
     * y se termina en `*`, con esquema y autoridad intactos. Sin espacio ni para esquema, autoridad, barra y asterisco: error.
     */
    internal fun patternFor(url: String): String {
        if (bytes(url) <= NetRuleSpec.MAX_PATTERN_BYTES) return url
        val sch = url.indexOf("://")
        val ue = if (sch < 0) -1 else url.indexOfAny(charArrayOf('/', '?', '#'), sch + 3).let { if (it < 0) url.length else it }
        val tooLong = "la URL es demasiado larga para una regla (máximo ${NetRuleSpec.MAX_PATTERN_BYTES} bytes de patrón)"
        require(ue >= 0) { tooLong }
        var p = url.substring(0, url.indexOfAny(charArrayOf('?', '#'), ue).let { if (it < 0) url.length else it })
        while (bytes(p) + 1 > NetRuleSpec.MAX_PATTERN_BYTES) {
            val cut = p.lastIndexOf('/', p.length - 2)
            require(cut >= ue) { tooLong }
            p = p.substring(0, cut + 1)
        }
        return "$p*"
    }

    private fun reasonOf(s: Int) = when (s) {
        200 -> "OK"; 201 -> "Created"; 202 -> "Accepted"; 204 -> "No Content"; 301 -> "Moved Permanently"
        302 -> "Found"; 304 -> "Not Modified"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 409 -> "Conflict"; 429 -> "Too Many Requests"; 500 -> "Internal Server Error"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"; else -> "Status"
    }
}
