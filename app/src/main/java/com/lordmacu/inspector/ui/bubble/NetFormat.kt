package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.net.Headers
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.NetItem
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.WsMessage
import com.lordmacu.inspector.net.header
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.WireValue

/** Formateo puro (sin Compose) de la pestaña Red y de Eventos. Todo el texto en español. */
internal object NetFormat {
    const val LOCK = "🔒"

    fun size(n: Int): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "%.1f MB".format(n / 1048576.0)
    }

    fun hex(b: ByteArray, max: Int = 4096): String {
        val sb = StringBuilder()
        val n = minOf(b.size, max)
        var i = 0
        while (i < n) {
            sb.append("%04x  ".format(i))
            val end = minOf(i + 16, n)
            for (j in i until end) sb.append("%02x ".format(b[j].toInt() and 0xFF))
            for (j in end until i + 16) sb.append("   ")
            sb.append(' ')
            for (j in i until end) { val c = b[j].toInt() and 0xFF; sb.append(if (c in 32..126) c.toChar() else '.') }
            sb.append('\n')
            i += 16
        }
        if (b.size > n) sb.append("… (${b.size - n} bytes más)\n")
        return sb.toString().trimEnd('\n')
    }

    /** JSON con sangría de 2 espacios, o null si el texto no parece JSON balanceado. */
    fun prettyJson(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || !((t.first() == '{' && t.last() == '}') || (t.first() == '[' && t.last() == ']'))) return null
        if (!isValidJson(t)) return null
        val sb = StringBuilder()
        var depth = 0
        var inStr = false
        var esc = false
        fun nl() { sb.append('\n'); repeat(depth) { sb.append("  ") } }
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (inStr) {
                sb.append(c)
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else when (c) {
                '"' -> { inStr = true; sb.append(c) }
                '{', '[' -> {
                    val close = if (c == '{') '}' else ']'
                    var k = i + 1
                    while (k < t.length && t[k].isWhitespace()) k++
                    if (k < t.length && t[k] == close) { sb.append(c).append(close); i = k } else {
                        sb.append(c); depth++; nl()
                    }
                }
                '}', ']' -> { depth--; if (depth < 0) return null; nl(); sb.append(c) }
                ',' -> { sb.append(c); nl() }
                ':' -> sb.append(": ")
                else -> if (!c.isWhitespace()) sb.append(c)
            }
            i++
        }
        return if (depth == 0 && !inStr) sb.toString() else null
    }

    /** Validador JSON mínimo (RFC 8259) para no reformatear texto que solo "parece" JSON. */
    internal fun isValidJson(t: String): Boolean {
        var i = 0
        fun ws() { while (i < t.length && t[i].isWhitespace()) i++ }
        fun str(): Boolean {
            if (i >= t.length || t[i] != '"') return false
            i++
            while (i < t.length) {
                val c = t[i++]
                if (c == '"') return true
                if (c == '\\') { if (i >= t.length) return false; i++ } else if (c < ' ') return false
            }
            return false
        }
        fun lit(w: String): Boolean = t.startsWith(w, i).also { if (it) i += w.length }
        fun num(): Boolean {
            val st = i
            while (i < t.length && (t[i].isDigit() || t[i] in ".eE+-")) i++
            return i > st && t.substring(st, i).toDoubleOrNull() != null
        }
        fun value(depth: Int): Boolean {
            if (depth > 200) return false
            ws()
            if (i >= t.length) return false
            when (t[i]) {
                '{' -> {
                    i++; ws()
                    if (i < t.length && t[i] == '}') { i++; return true }
                    while (true) {
                        ws(); if (!str()) return false
                        ws(); if (i >= t.length || t[i] != ':') return false
                        i++
                        if (!value(depth + 1)) return false
                        ws(); if (i >= t.length) return false
                        if (t[i] == ',') { i++; continue }
                        if (t[i] == '}') { i++; return true }
                        return false
                    }
                }
                '[' -> {
                    i++; ws()
                    if (i < t.length && t[i] == ']') { i++; return true }
                    while (true) {
                        if (!value(depth + 1)) return false
                        ws(); if (i >= t.length) return false
                        if (t[i] == ',') { i++; continue }
                        if (t[i] == ']') { i++; return true }
                        return false
                    }
                }
                '"' -> return str()
                't' -> return lit("true")
                'f' -> return lit("false")
                'n' -> return lit("null")
                else -> return num()
            }
        }
        if (!value(0)) return false
        ws()
        return i == t.length
    }

    /** ¿Parece texto UTF-8? Tolera una secuencia final cortada por el límite de muestreo. */
    internal fun looksText(b: ByteArray): Boolean {
        if (b.isEmpty()) return true
        val n = minOf(b.size, 512)
        for (i in 0 until n) { val c = b[i].toInt() and 0xFF; if (c < 9 || (c in 14..31) || c == 127) return false }
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val r = dec.decode(java.nio.ByteBuffer.wrap(b, 0, n), java.nio.CharBuffer.allocate(n + 1), n == b.size)
        return !r.isError
    }

    const val MAX_TEXT = 64 * 1024

    private fun capText(s: String): String =
        if (s.length > MAX_TEXT) s.take(MAX_TEXT) + "\n… (${s.length - MAX_TEXT} caracteres más)" else s

    /** Cuerpo legible (máx. ~64 KiB mostrados): protobuf/gRPC decodificado, JSON con sangría, texto, o hex. */
    fun bodyText(headers: Headers, body: ByteArray, decoded: String? = null): String {
        if (decoded != null) return capText(decoded)
        if (body.isEmpty()) return "(sin cuerpo)"
        val ct = headers.header("content-type")?.lowercase().orEmpty()
        val isText = ct.contains("json") || ct.startsWith("text/") || ct.contains("xml") ||
            ct.contains("javascript") || ct.contains("x-www-form-urlencoded") || looksText(body)
        if (!isText) return "(binario, ${size(body.size)})\n" + hex(body)
        val big = body.size > MAX_TEXT
        val s = String(if (big) body.copyOf(MAX_TEXT) else body, Charsets.UTF_8)
        return if (big) s + "\n… (${body.size - MAX_TEXT} bytes más)" else (prettyJson(s) ?: s)
    }

    fun wsOpcode(op: Int) = when (op) {
        1 -> "texto"; 2 -> "binario"; 8 -> "cierre"; 9 -> "ping"; 10 -> "pong"; else -> "op$op"
    }

    fun wsText(m: WsMessage): String =
        if (m.opcode == 1 && m.text != null) m.text!! else if (m.bytes.isEmpty()) "" else hex(m.bytes, 256)

    fun duration(startNs: Long, endNs: Long): String {
        val ms = (endNs - startNs) / 1_000_000
        return if (ms < 0) "" else if (ms < 1000) "$ms ms" else "%.1f s".format(ms / 1000.0)
    }

    /** Destino legible de una conexión sin HTTP. */
    fun target(connId: Long) = "conexión #$connId"

    /** Destino de una fila: `host:port` si el agente lo anunció (`net.conn`), si no `conexión #id`. */
    fun target(e: NetEntry) = e.peer ?: target(e.connId)

    /** Línea de lista de una fila de red. */
    internal fun entryLine(e: NetEntry): String {
        val lock = if (e.tls) "🔒 " else ""
        val cut = if (e.cut) " · cortado" else ""
        if (e.encrypted) return "🔒 cifrado · ${target(e)} · ↑ ${size(e.bytesOut.toInt())} ↓ ${size(e.bytesIn.toInt())}"
        return when (val item = e.item) {
            is HttpExchange -> {
                val st = if (item.status > 0) item.status.toString() else "…"
                val len = item.respBody.size.takeIf { it > 0 }?.let { " · " + size(it) }.orEmpty()
                val tm = duration(item.startTs, item.endTs).takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                val proto = if (item.protocol != "HTTP/1.1") " · ${item.protocol}" else ""
                val msgs = if (e.ws) " · ${e.wsMessages.size} mensajes" else ""
                // Lo importante (estado, tamaño, tiempo, método) va primero: lo que se corta es el medio de la URL.
                lock + (if (e.ws) "[WS] " else "") + st + len + tm + proto + msgs + cut + " · " + item.method + " " + midCut(item.url, 70)
            }
            is WsMessage -> lock + "[WS] " + target(e) + " · ${e.wsMessages.size} mensajes" +
                (e.wsMessages.lastOrNull()?.let { " · último: " + (if (it.outgoing) "↑ " else "↓ ") + wsText(it).replace('\n', ' ').take(60) }.orEmpty())
            is RawChunk -> lock + (if (item.outgoing) "↑ " else "↓ ") + "crudo ${size(item.bytes.size)} · " + target(e) + cut
        }
    }

    /** Recorta por el medio ("https://host…/final") para conservar host y nombre del recurso. */
    internal fun midCut(s: String, max: Int): String =
        if (s.length <= max) s else s.take(max * 2 / 3) + "…" + s.takeLast(max - max * 2 / 3 - 1)

    // ---------------- Copiar ----------------

    /** Texto breve de la fila para la confirmación ("GET https://…"). */
    fun copyLabel(e: NetEntry): String = when (val i = e.item) {
        is HttpExchange -> i.method + " " + midCut(i.url, 60)
        else -> target(e)
    }

    private val URL_RE = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]*)(.*)$")

    /** (host:port, ruta) de la fila; la ruta puede ir vacía. */
    fun hostAndPath(e: NetEntry): Pair<String, String> {
        val i = e.item as? HttpExchange ?: return target(e) to ""
        val m = URL_RE.find(i.url)
        val authority = m?.groupValues?.get(1) ?: i.reqHeaders.header(":authority") ?: i.reqHeaders.header("host") ?: e.peer
            ?: return "" to i.url
        val rest = m?.groupValues?.get(2) ?: i.url
        val port = e.peer?.substringAfterLast(':', "")?.takeIf { it.isNotEmpty() }
        val host = if (':' in authority.substringAfterLast(']') || port == null) authority else "$authority:$port"
        return host to rest.ifEmpty { "/" }
    }

    /** Tope del texto copiado: el portapapeles pasa por Binder (~1 MB, UTF-16), así que se queda corto. */
    const val MAX_COPY = 200_000

    /** Cuerpos mayores no se incluyen en el comando cURL. */
    const val MAX_CURL_BODY = 64 * 1024

    /** Texto UTF-8 estricto, o null si los bytes no son UTF-8 válido. */
    internal fun strictText(b: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(b)).toString()
    }.getOrNull()

    private fun isTextBody(headers: Headers, body: ByteArray): Boolean {
        val ct = headers.header("content-type")?.lowercase().orEmpty()
        return ct.contains("json") || ct.startsWith("text/") || ct.contains("xml") ||
            ct.contains("javascript") || ct.contains("x-www-form-urlencoded") || looksText(body)
    }

    /** Texto del cuerpo si es texto UTF-8 válido; null si hay que tratarlo como binario. */
    private fun bodyAsString(headers: Headers, body: ByteArray): String? =
        if (!isTextBody(headers, body) || encodingUnknown(headers)) null
        else strictText(body)?.takeIf { '\u0000' !in it }

    private val KNOWN_ENCODINGS = setOf("gzip", "x-gzip", "deflate", "identity")

    private fun encodingTokens(h: Headers): List<String> =
        h.header("content-encoding")?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }.orEmpty()

    /** Content-Encoding que el agente no descomprime (br, zstd...): el cuerpo guardado sigue comprimido. */
    private fun encodingUnknown(h: Headers) = encodingTokens(h).any { it !in KNOWN_ENCODINGS }

    /** Content-Encoding gzip/deflate: el agente ya descomprimió el cuerpo guardado. */
    private fun wasDecompressed(h: Headers) = encodingTokens(h).let { t -> t.isNotEmpty() && !encodingUnknown(h) && t.any { it != "identity" } }

    private fun copyBody(headers: Headers, body: ByteArray, decoded: String?): String = when {
        decoded != null -> decoded
        body.isEmpty() -> ""
        else -> bodyAsString(headers, body) ?: ("(binario, ${size(body.size)}, en hex)\n" + hex(body, MAX_COPY / 8))
    }

    private fun headLines(h: Headers) = h.joinToString("") { it.first + ": " + it.second + "\n" }

    private fun encodingNote(h: Headers): String =
        if (wasDecompressed(h)) "(cuerpo descomprimido; content-encoding original: ${h.header("content-encoding")})\n" else ""

    private fun capCopy(s: String): String {
        if (s.length <= MAX_COPY) return s
        var n = MAX_COPY
        if (s[n - 1].isHighSurrogate()) n-- // no partir un par sustituto
        return s.take(n) + "\n… (recortado)"
    }

    private fun wsLines(msgs: List<WsMessage>) =
        msgs.joinToString("") { (if (it.outgoing) "↑ " else "↓ ") + wsOpcode(it.opcode) + ": " + wsText(it) + "\n" }

    /** Intercambio completo como texto HTTP (URL absoluta, protocolo tal cual), listo para el portapapeles. */
    fun exchangeAsText(e: NetEntry): String {
        val sb = StringBuilder()
        when (val item = e.item) {
            is HttpExchange -> {
                val cut = item.truncated || e.cut
                sb.append("${item.method} ${item.url} ${item.protocol}\n")
                sb.append(headLines(item.reqHeaders)).append(encodingNote(item.reqHeaders)).append('\n')
                sb.append(copyBody(item.reqHeaders, item.reqBody, item.reqDecoded)).append('\n')
                if (cut && item.reqBody.isNotEmpty()) sb.append("(petición cortada: cuerpo posiblemente incompleto)\n")
                sb.append("--- respuesta: ${if (item.status > 0) item.status.toString() else "sin respuesta"} ---\n")
                sb.append(headLines(item.respHeaders)).append(encodingNote(item.respHeaders)).append('\n')
                sb.append(copyBody(item.respHeaders, item.respBody, item.respDecoded)).append('\n')
                if (cut) sb.append("(el flujo se cortó: el contenido puede estar incompleto)\n")
                if (e.wsMessages.isNotEmpty()) sb.append("--- mensajes WebSocket (${e.wsMessages.size}) ---\n").append(wsLines(e.wsMessages))
            }
            is WsMessage -> sb.append("WebSocket · ${target(e)}\n").append(wsLines(e.wsMessages.ifEmpty { listOf(item) }))
            is RawChunk -> {
                sb.append((if (item.outgoing) "↑ saliente " else "↓ entrante ") + size(item.bytes.size) + " · " + target(e) + "\n")
                sb.append(hex(item.bytes, MAX_COPY / 8)).append('\n')
            }
        }
        return capCopy(sb.toString())
    }

    private val SKIP_CURL = setOf(
        "host", "connection", "keep-alive", "transfer-encoding", "upgrade", "te", "proxy-connection",
        "content-length", // curl calcula el largo
    )

    /** Comillas simples POSIX. Todo dato capturado (método, URL, cabeceras, cuerpo) pasa por aquí. */
    private fun sh(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Comando curl equivalente (shell POSIX: bash/zsh/sh), o un aviso si la fila no es HTTP. */
    fun exchangeAsCurl(e: NetEntry): String {
        val item = e.item as? HttpExchange ?: return "# (esta fila no es una petición HTTP)"
        val full = buildCurl(e, item, includeBody = true)
        // Nunca se corta a media comilla o here-doc: si no cabe, se omite el cuerpo.
        return if (full.length <= MAX_COPY) full else buildCurl(e, item, includeBody = false)
    }

    private fun buildCurl(e: NetEntry, item: HttpExchange, includeBody: Boolean): String {
        val head = StringBuilder("# bash/zsh/sh (no sirve en cmd.exe ni PowerShell)\n")
        if (item.truncated || e.cut) head.append("# AVISO: cuerpo incompleto\n")
        val parts = ArrayList<String>()
        parts += "curl"
        val h2 = item.protocol.lowercase().let { it == "h2" || it == "http/2" || it == "http/2.0" }
        if (h2) parts += if (item.url.startsWith("http://", true)) "--http2-prior-knowledge" else "--http2"
        parts += if (item.method.equals("HEAD", true)) "-I" else "-X " + sh(item.method)
        // content-encoding solo se quita si el agente descomprimió el cuerpo (gzip/deflate); br/zstd se dejan tal cual.
        val dropEnc = encodingTokens(item.reqHeaders).let { t -> t.isNotEmpty() && !encodingUnknown(item.reqHeaders) }
        item.reqHeaders.filter {
            !it.first.startsWith(":") && it.first.lowercase() !in SKIP_CURL && !(dropEnc && it.first.equals("content-encoding", true))
        }.forEach { parts += "-H " + sh(it.first + ": " + it.second) }
        parts += sh(item.url)
        val body = item.reqBody
        var stdin = ""
        if (body.isNotEmpty()) {
            val txt = bodyAsString(item.reqHeaders, body)
            when {
                !includeBody || body.size > MAX_CURL_BODY ->
                    head.append("# cuerpo ${if (txt == null) "binario " else ""}omitido (${size(body.size)}): demasiado grande para el comando\n")
                txt != null -> parts += "--data-binary " + sh(txt)
                else -> {
                    // Binario: se decodifica de base64 por stdin (portable; printf '\x..' no lo es en dash).
                    stdin = java.util.Base64.getMimeEncoder(76, "\n".toByteArray()).encodeToString(body) + "\nB64\n"
                    parts += "--data-binary @-"
                }
            }
        }
        val cmd = (if (stdin.isEmpty()) "" else "base64 -d <<'B64' | ") + parts.joinToString(" \\\n  ") + (if (stdin.isEmpty()) "" else "\n$stdin")
        return head.toString() + cmd
    }

    // ---------------- Eventos ----------------

    private fun plain(v: WireValue): String = when (v) {
        is WireValue.Str -> v.text + if (v.truncated) "…" else ""
        else -> TextFormat.value(v)
    }

    private val PRIO = mapOf(2 to "V", 3 to "D", 4 to "I", 5 to "W", 6 to "E", 7 to "A")

    private val CLASS_TOKEN = Regex("[A-Za-z_$][A-Za-z0-9_$]*(?:[.][A-Za-z_$][A-Za-z0-9_$]*)+")

    /** Cambia los nombres de clase ofuscados que aparezcan en [s] por los reales (lo que no sea clase del mapping queda igual). */
    private fun real(s: String, names: NameResolver): String = if (names === NameResolver.Raw) s else CLASS_TOKEN.replace(s) { names.dotted(it.value) }

    private fun realPlain(v: WireValue, names: NameResolver) =
        if (v is WireValue.Obj) names.cls(v.classSig) + "@" + Integer.toHexString(v.hash) else real(plain(v), names)

    /** (clase real, mensaje, frames reales) de una excepción del agente: `[clase, mensaje, "a.b.c.m", línea]`. */
    private fun excInfo(v: List<WireValue>, names: NameResolver): Triple<String, String, List<String>>? {
        val cls = (v.getOrNull(0) as? WireValue.Str)?.text ?: return null
        val m = (v.getOrNull(2) as? WireValue.Str)?.text ?: return null
        val line = (v.getOrNull(3) as? WireValue.IntV)?.v ?: -1
        return Triple(names.dotted(cls), plain(v[1]), names.retrace(m, line))
    }

    /** Una línea por evento, con formato propio según la categoría. */
    fun eventLine(h: Hook, defs: Map<Int, HookDef>, names: NameResolver = NameResolver.Raw): String {
        val d = defs[h.hookId] ?: return TextFormat.hookLine(h, defs)
        val v = h.values
        return when (d.category) {
            "log" -> {
                val prio = (v.getOrNull(0) as? WireValue.IntV)?.v
                if (v.size >= 3 && prio != null) "${PRIO[prio] ?: prio}/${plain(v[1])}: ${plain(v[2])}"
                else d.name + " " + v.joinToString(" ") { plain(it) }
            }
            "sql" -> "SQL " + (TextFormat.special(d, v) ?: (v.firstOrNull()?.let { plain(it) }.orEmpty() +
                if (v.size > 1) "  args=" + v.drop(1).joinToString(", ") { plain(it) } else ""))
            "exception" -> excInfo(v, names)?.let { (c, msg, fr) -> d.name + " " + c + " · " + msg + " · " + fr.joinToString(if (fr.any { it.endsWith("(ambiguo)") }) " | " else " ← ") }
                ?: (d.name + " " + v.joinToString(" · ") { plain(it) })
            "prefs" -> d.name + " " + (TextFormat.special(d, v) ?: v.joinToString(" ") { plain(it) })
            "intent" -> d.name + " " + v.joinToString(" · ") { realPlain(it, names) }
            "crypto" -> d.name + " " + v.joinToString(" ") { plain(it) }
            "dexload" -> d.name + " " + v.joinToString(" ") { realPlain(it, names) }
            else -> d.name + " " + v.joinToString(" ") { plain(it) }
        }.trimEnd()
    }

    /** Detalle completo: cabecera y cada valor completo (bytes en hex). */
    fun eventDetail(
        row: com.lordmacu.inspector.store.HookRow, defs: Map<Int, HookDef>, threads: Map<Int, String>,
        names: NameResolver = NameResolver.Raw,
    ): List<String> {
        val h = row.hook
        val d = defs[h.hookId]
        val out = ArrayList<String>()
        out += "#${row.seq} · [${d?.category?.let { categoryLabel(it) } ?: "?"}] ${d?.name ?: "hook#${h.hookId}"}"
        out += "hilo ${threads[h.tid] ?: "?"} (${h.tid}) · fase ${if (h.phase == 0) "entrada" else "retorno"} · t=${h.ts} ns" +
            if (h.objId != 0L) " · objeto #${h.objId}" else ""
        if (d?.category == "exception") excInfo(h.values, names)?.let { (c, _, fr) ->
            out += "clase real: $c"; fr.forEach { out += "  en $it" }
        }
        if (h.values.isEmpty()) out += "(sin valores)"
        h.values.forEachIndexed { i, x ->
            out += when (x) {
                is WireValue.Bytes -> "valor$i = bytes[${x.totalLen}]" + (if (x.truncated) " (cortado por el agente)" else "") +
                    (if (x.data.size < x.totalLen) " · mostrando ${x.data.size}" else "") + "\n" + hex(x.data)
                is WireValue.Str -> "valor$i = " + (if (d?.category == "intent" || d?.category == "dexload") real(x.text, names) else x.text) + if (x.truncated) "  (cortado por el agente)" else ""
                else -> "valor$i = " + TextFormat.value(x)
            }
        }
        return out
    }
}
