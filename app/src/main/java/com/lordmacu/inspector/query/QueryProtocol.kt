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

    // ---- Memoria (fase 5): nombres reales; los topes ya vienen recortados al rango admitido ----
    sealed interface MemoryQuery : QueryRequest
    data class HeapHisto(val pkg: String, val top: Int) : MemoryQuery
    data class Heap(val pkg: String, val cls: String, val max: Int, val sub: Boolean) : MemoryQuery
    /** Por [handle] o por [cls]+[hash] (hexadecimal en la línea, aquí con signo); [field] = índice a abrir, [from] = desde dónde (arreglos). */
    data class Object(val pkg: String, val handle: Long?, val cls: String?, val hash: Int?, val field: Int?, val from: Int) : MemoryQuery
    data class Referrers(val pkg: String, val handle: Long) : MemoryQuery
    data class Alloc(val pkg: String, val seconds: Int, val every: Int) : MemoryQuery
    data class Statics(val pkg: String, val cls: String, val field: Int?) : MemoryQuery
    /** [pattern] ya decodificado (texto, o dígitos hex si [hex]); [where] = bits 1 String, 2 char[], 4 byte[]. */
    data class HeapText(val pkg: String, val pattern: String, val ignoreCase: Boolean, val hex: Boolean, val where: Int, val max: Int) : MemoryQuery
    data class Capture(
        val pkg: String, val cls: String, val method: String, val sig: String?, val depth: Int,
        val copyThis: Boolean, val copyArgs: Boolean, val copyRet: Boolean, val rate: Int?, val off: Boolean,
    ) : MemoryQuery
    /** Sin [text]: ascendente desde [after]; con [text]: más nuevas primero, página siguiente con [before]. */
    data class Captures(val pkg: String, val session: Long?, val method: String?, val text: String?, val limit: Int, val after: Long, val before: Long = Long.MAX_VALUE) : MemoryQuery
    data class CaptureGet(val pkg: String, val id: Long, val session: Long?) : MemoryQuery

    object Apps : QueryRequest
    data class AllowCall(val pkg: String, val on: Boolean) : QueryRequest

    /** Línea bien formada pero con un argumento inválido que merece su propio mensaje (`err <message>`). */
    data class Invalid(val message: String) : QueryRequest
}

/** Una línea de texto por pedido; respuesta `ok <n>\n` + n bytes de JSON, o `err <motivo>\n`. Nunca se ejecuta nada. */
object QueryProtocol {
    const val MAX_MAPPING_BYTES = 200L shl 20
    const val MAX_LINE = 4096  // los comandos de la fase 3 siguen limitados a 512 en parse()
    internal const val MAX_LINE_LEGACY = 512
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

    private val CLASS_RAW = Regex("^[A-Za-z0-9_.$%-]{1,300}$")
    // nombre ya decodificado: `com.x.Y`, `[I`, `[Ljava/lang/String;`, `[[Lcom.x.Y;`
    private val CLASS_NAME = Regex("^\\[{0,255}[A-Za-z0-9_.$;/]{1,200}$")
    private val HASH_HEX = Regex("^[0-9a-fA-F]{1,8}$")

    /** Clase en la línea: tal cual, o con %XX (ctl.ps1 codifica `[` y `;`, que el sh interno no puede ver); solo ASCII imprimible. */
    internal fun decodeClass(t: String): String? {
        if (!CLASS_RAW.matches(t)) return null
        val out = StringBuilder()
        var i = 0
        while (i < t.length) {
            if (t[i] == '%') {
                val h = t.substring(i + 1, minOf(i + 3, t.length))
                if (h.length != 2 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val b = h.toInt(16)
                if (b !in 0x21..0x7e) return null
                out.append(b.toChar()); i += 3
            } else { out.append(t[i]); i++ }
        }
        return out.toString().takeIf { CLASS_NAME.matches(it) }
    }
    // texto libre (patrón de heap-text, --sig, --text): siempre %XX; ctl.ps1 lo codifica y InspectorCtl lo pasa tal cual
    private val TEXT_TOKEN = Regex("^[A-Za-z0-9._+%-]{1,300}$")

    /** Texto UTF-8 con %XX (patrón de `heap-text`, `--sig`, `--text`); null si es inválido, vacío, con controles o de más de 128 caracteres. */
    internal fun decodeText(t: String): String? = decodeTextRaw(t)?.takeIf { it.length <= MAX_TEXT }

    private const val MAX_TEXT = 128
    private const val TOO_LONG = "Texto demasiado largo (máx. 128)"

    /** Igual que [decodeText] pero sin el tope de largo (para poder explicarlo). */
    private fun decodeTextRaw(t: String): String? {
        if (!TEXT_TOKEN.matches(t)) return null
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < t.length) {
            if (t[i] == '%') {
                val h = t.substring(i + 1, minOf(i + 3, t.length))
                if (h.length != 2 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                out.write(h.toInt(16)); i += 3
            } else { out.write(t[i].code); i++ }
        }
        val v = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { return null }
        return v.takeIf { it.isNotEmpty() && it.none { c -> c < ' ' || c.code == 127 } }
    }

    /** Opciones `--x [valor]` desde [from]; null si hay una desconocida, repetida o sin valor. */
    private fun opts(t: List<String>, from: Int, valued: Set<String>, flags: Set<String>): Map<String, String?>? {
        val m = HashMap<String, String?>()
        var i = from
        while (i < t.size) {
            val k = t[i]
            when {
                k in flags && k !in m -> { m[k] = null; i++ }
                k in valued && k !in m && i + 1 < t.size -> { m[k] = t[i + 1]; i += 2 }
                else -> return null
            }
        }
        return m
    }

    /** Entero >= 0 recortado a [lo]..[hi]; [def] si falta; null si no es número. */
    private fun num(s: String?, def: Int, lo: Int, hi: Int): Int? =
        if (s == null) def else s.toIntOrNull()?.takeIf { it >= 0 }?.coerceIn(lo, hi)

    /** (válido, id): sin valor o `live` = (true, null). */
    private fun sessionOf(s: String?): Pair<Boolean, Long?> {
        if (s == null || s == "live") return true to null
        val id = s.toLongOrNull()?.takeIf { it > 0 }
        return (id != null) to id
    }

    private fun isHex(s: String) = s.isNotEmpty() && s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun whereBits(w: String?): Int? {
        if (w == null) return 7
        val parts = w.split(',')
        if (parts.any { it != "s" && it != "c" && it != "b" }) return null
        return parts.distinct().sumOf { if (it == "s") 1 else if (it == "c") 2 else 4 }
    }

    private fun parseMemory(cmd: String, pkg: String, p: List<String>): QueryRequest? = when (cmd) {
        "heap-histo" -> opts(p, 2, setOf("--top"), emptySet())?.let { o -> num(o["--top"], 100, 1, 5000)?.let { QueryRequest.HeapHisto(pkg, it) } }
        "heap" -> (if (p.size < 3) null else decodeClass(p[2]))?.let { cls ->
            opts(p, 3, setOf("--max"), setOf("--sub"))?.let { o -> num(o["--max"], 200, 1, 1000)?.let { QueryRequest.Heap(pkg, cls, it, "--sub" in o) } }
        }
        "object" -> if (p.size < 3) null else opts(p, 3, setOf("--field", "--from"), emptySet())?.let { o ->
            val f = o["--field"]?.toIntOrNull()?.takeIf { it >= 0 }
            val from = num(o["--from"], 0, 0, Int.MAX_VALUE)
            if ((o["--field"] != null && f == null) || from == null) null
            else p[2].substringBeforeLast('@', "").takeIf { '@' in p[2] }?.let { c ->
                val h = p[2].substringAfterLast('@')
                val cls = decodeClass(c)
                if (cls == null || !HASH_HEX.matches(h)) null else QueryRequest.Object(pkg, null, cls, h.toLong(16).toInt(), f, from)
            } ?: p[2].takeIf { '@' !in it }?.toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Object(pkg, it, null, null, f, from) }
        }
        "referrers" -> if (p.size == 3) p[2].toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Referrers(pkg, it) } else null
        "alloc" -> if (p.size < 3) null else p[2].toIntOrNull()?.takeIf { it >= 1 }?.let { sec ->
            opts(p, 3, setOf("--every"), emptySet())?.let { o -> num(o["--every"], 64, 1, 65536)?.let { QueryRequest.Alloc(pkg, minOf(sec, 60), it) } }
        }
        "statics" -> (if (p.size < 3) null else decodeClass(p[2]))?.let { cls -> opts(p, 3, setOf("--field"), emptySet())?.let { o ->
            val f = o["--field"]?.toIntOrNull()?.takeIf { it >= 0 }
            if (o["--field"] != null && f == null) null else QueryRequest.Statics(pkg, cls, f)
        } }
        "heap-text" -> if (p.size < 3) QueryRequest.Invalid("Escribe qué buscar") else opts(p, 3, setOf("--in", "--max"), setOf("--ci", "--hex"))?.let { o ->
            val pat = decodeTextRaw(p[2])
            val where = whereBits(o["--in"])
            val max = num(o["--max"], 100, 1, 500)
            when {
                pat == null || where == null || max == null -> null
                pat.length > MAX_TEXT -> QueryRequest.Invalid(TOO_LONG)
                "--hex" in o && !isHex(pat.filterNot { it.isWhitespace() }) ->
                    QueryRequest.Invalid("Hex inválido: usa pares de dígitos (0-9, a-f), por ejemplo 6a7b")
                else -> QueryRequest.HeapText(pkg, pat, "--ci" in o, "--hex" in o, where, max)
            }
        }
        "capture" -> if (p.size < 3 || !METHOD_TOKEN.matches(p[2]) || !p[2].contains('.')) null
            else opts(p, 3, setOf("--sig", "--depth", "--rate"), setOf("--no-this", "--no-args", "--no-ret", "--off"))?.let { o ->
                val sig = o["--sig"]?.let { decodeText(it) }
                val depth = num(o["--depth"], 3, 1, 8)
                val rate = o["--rate"]?.let { num(it, 20, 1, 1000) }
                if ((o["--sig"] != null && sig == null) || depth == null || (o["--rate"] != null && rate == null)) null
                else QueryRequest.Capture(pkg, p[2].substringBeforeLast('.'), p[2].substringAfterLast('.'), sig, depth,
                    "--no-this" !in o, "--no-args" !in o, "--no-ret" !in o, rate, "--off" in o)
            }
        "captures" -> opts(p, 2, setOf("--session", "--method", "--text", "--limit", "--after", "--before"), emptySet())?.let { o ->
            val (ok, sid) = sessionOf(o["--session"])
            val method = o["--method"]?.takeIf { METHOD_TOKEN.matches(it) }
            val text = o["--text"]?.let { decodeText(it) }
            val limit = num(o["--limit"], 50, 1, 200)
            val before = if (o["--before"] == null) Long.MAX_VALUE else o["--before"]!!.toLongOrNull()?.takeIf { it > 0 }
            val after = if (o["--after"] == null) 0L else o["--after"]!!.toLongOrNull()?.takeIf { it >= 0 }
            if (o["--before"] != null && o["--text"] == null) QueryRequest.Invalid("--before solo se usa con --text (más nuevas primero); sin texto pagina con --after")
            else if (o["--after"] != null && o["--text"] != null) QueryRequest.Invalid("--after no se combina con --text; con texto pagina con --before")
            else if (!ok || (o["--method"] != null && method == null) || (o["--text"] != null && text == null) || limit == null || after == null || before == null) null
            else QueryRequest.Captures(pkg, sid, method, text, limit, after, before)
        }
        "capture-get" -> if (p.size < 3) null else p[2].toLongOrNull()?.takeIf { it > 0 }?.let { id ->
            opts(p, 3, setOf("--session"), emptySet())?.let { o -> sessionOf(o["--session"]).let { (ok, sid) -> if (ok) QueryRequest.CaptureGet(pkg, id, sid) else null } }
        }
        else -> null
    }

    /**
     * Sin comillas = `split(' ')` exacto. Con `"…"` al inicio de un token admite `\"` y `\\` (igual que `quoteArg` del CLI);
     * null si falta el cierre o algo pega con la comilla de cierre.
     */
    fun tokenize(line: String): List<String>? {
        val s = line.trim()
        if ('"' !in s) return s.split(' ')
        val out = ArrayList<String>()
        var i = 0
        while (i <= s.length) {
            val tok = StringBuilder()
            if (i < s.length && s[i] == '"') {
                i++
                while (i < s.length && s[i] != '"') {
                    if (s[i] == '\\') { if (s.getOrNull(i + 1).let { it != '"' && it != '\\' }) return null; i++ }  // solo \" y \\
                    tok.append(s[i]); i++
                }
                if (i >= s.length) return null
                i++
                if (i < s.length && s[i] != ' ') return null
            } else {
                while (i < s.length && s[i] != ' ') tok.append(s[i++])
            }
            out += tok.toString(); i++
        }
        return out
    }

    /** Comandos con tope de línea de [MAX_LINE]; los demás siguen en [MAX_LINE_LEGACY] (el servidor corta sin responder). */
    internal val NEW_COMMANDS = setOf("apps", "allow-call")

    fun parse(line: String): QueryRequest? {
        val p = tokenize(line) ?: return null
        if (p[0] == "apps") return if (p.size == 1) QueryRequest.Apps else null
        val pkg = p.getOrNull(1)?.takeIf { it.length <= 255 && PackageGuard.isValidName(it) } ?: return null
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
            p[0] == "allow-call" && p.size == 3 && (p[2] == "on" || p[2] == "off") -> QueryRequest.AllowCall(pkg, p[2] == "on")
            p[0] == "sessions" && p.size == 2 -> QueryRequest.Sessions(pkg)
            else -> parseMemory(p[0], pkg, p)
        }
    }

    fun ok(json: ByteArray): ByteArray = "ok ${json.size}\n".toByteArray() + json

    fun err(msg: String): ByteArray = "err ${msg.replace('\n', ' ').replace('\r', ' ')}\n".toByteArray()
}
