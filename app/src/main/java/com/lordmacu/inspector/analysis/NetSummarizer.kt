package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.net.HttpExchange

data class NetRow(
    val id: Long, val connId: Long, val method: String, val url: String, val host: String, val path: String, val endpoint: String,
    val status: Int, val reqBytes: Long, val respBytes: Long, val startTs: Long, val endTs: Long, val lastSeq: Long,
)

/** Resumen de un intercambio HTTP. `host` sin puerto, `path` sin query; el endpoint cambia los segmentos numéricos por `{n}`. O(largo de la URL). */
object NetSummarizer {
    private val URL = Regex("""^(?:[A-Za-z][A-Za-z0-9+.-]*://)?([^/?#]*)([^?#]*)""")

    fun row(id: Long, lastSeq: Long, x: HttpExchange): NetRow {
        val m = URL.find(x.url)
        val authority = m?.groupValues?.get(1).orEmpty().substringAfterLast('@')
        val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        val path = m?.groupValues?.get(2).orEmpty().ifEmpty { "/" }
        val method = x.method.uppercase()
        return NetRow(
            id, x.connId, method, x.url, host, path, endpoint(method, host, path), x.status,
            x.reqBody.size.toLong(), x.respBody.size.toLong(), x.startTs, x.endTs, lastSeq,
        )
    }

    /** `"GET 127.0.0.1/items/{n}"`. */
    fun endpoint(method: String, host: String, path: String): String {
        val p = path.split('/').joinToString("/") { if (it.isNotEmpty() && it.all(Char::isDigit)) "{n}" else it }
        return "$method $host$p"
    }
}
