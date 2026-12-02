package com.lordmacu.inspector.query

import com.lordmacu.inspector.daemon.PackageGuard
import com.lordmacu.inspector.intervene.InterventionJson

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

    // ---- Intervenir (fase 7): textos ya decodificados (%XX); los ids de punto/regla van en 1..65534 ----
    sealed interface IvQuery : QueryRequest
    /**
     * [op]: set | list | clear | resume | frame | set-local | wait. [method] = `Clase.método`. En clear [id] es el punto; en resume/frame/set-local
     * es el parkId (-1 = todos); [mode] de resume: 0 seguir, 1 into, 2 over, 3 out. [timeoutS] = tope de la pausa (set) o de la espera (wait).
     */
    data class Bp(
        val pkg: String, val op: String, val method: String = "", val sig: String? = null, val line: Int = -1, val once: Boolean = false,
        val main: Boolean = false, val timeoutS: Int = 0, val cond: String = "", val id: Int = 0, val mode: Int = 0, val depth: Int = 0,
        val slot: Int = 0, val value: com.lordmacu.inspector.wire.InputValue? = null,
    ) : IvQuery
    /** [op]: return | arg | list | clear. [argIndex] solo en arg. */
    data class Rule(
        val pkg: String, val op: String, val method: String = "", val sig: String? = null, val argIndex: Int = 0,
        val value: com.lordmacu.inspector.wire.InputValue? = null, val cond: String = "", val once: Boolean = false, val id: Int = 0,
    ) : IvQuery
    /** [op]: add | list | clear. [method] "" = cualquiera. El cuerpo: [body] en la línea, o [bodyLen] bytes tras ella. */
    data class NetRule(
        val pkg: String, val op: String, val method: String = "", val pattern: String = "", val status: Int = 200,
        val headers: List<String> = emptyList(), val body: String? = null, val bodyLen: Long = 0, val once: Boolean = false, val id: Int = 0,
    ) : IvQuery
    /** [op]: status | undo-all | log | allow. */
    data class Iv(val pkg: String, val op: String, val session: Long? = null, val after: Long = 0, val limit: Int = 200, val on: Boolean = false) : IvQuery

    /** Línea bien formada pero con un argumento inválido que merece su propio mensaje (`err <message>`). */
    data class Invalid(val message: String) : QueryRequest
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
    // intervenir: lo que deja pasar tools/ctl.ps1 (patrones de URL llevan / : = , @), siempre con %XX para el resto
    private val IV_TOKEN = Regex("^[A-Za-z0-9._+%:/=,@$-]{1,300}$")
    private val TEXT_TOKEN = Regex("^[A-Za-z0-9._+%-]{1,300}$")

    /** Texto UTF-8 con %XX (patrón de `heap-text`, `--sig`, `--text`); null si es inválido, vacío, con controles o de más de 128 caracteres. */
    internal fun decodeText(t: String): String? = decodeTextRaw(t)?.takeIf { it.length <= MAX_TEXT }

    private const val MAX_TEXT = 128
    private const val TOO_LONG = "Texto demasiado largo (máx. 128)"

    /** Igual que [decodeText] pero sin el tope de largo (para poder explicarlo). */
    private fun decodeTextRaw(t: String, wide: Boolean = false): String? {
        if (!(if (wide) IV_TOKEN else TEXT_TOKEN).matches(t)) return null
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

    private const val MAX_NET_BODY = 1L shl 20

    private fun ivId(s: String?) = s?.toIntOrNull()?.takeIf { it in 1..65534 }

    /** parkId o `all` (-1). */
    private fun parkRef(s: String?) = if (s == "all") -1 else s?.toIntOrNull()?.takeIf { it > 0 }

    /** `<valor>` con %XX decodificado y leído; si no vale, `err` con el motivo. */
    private fun withValue(t: String?, f: (com.lordmacu.inspector.wire.InputValue) -> QueryRequest?): QueryRequest? {
        val txt = t?.let { decodeTextRaw(it, true) } ?: return QueryRequest.Invalid("Valor inválido: escríbelo con %XX (por ejemplo %22hola%22)")
        val v = try { InterventionJson.parseValue(txt) } catch (e: IllegalArgumentException) { return QueryRequest.Invalid(e.message ?: "Valor inválido") }
        return f(v)
    }

    private fun parseBp(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "set" -> if (p.size < 4 || !METHOD_TOKEN.matches(p[3]) || '.' !in p[3]) null
            else opts(p, 4, setOf("--sig", "--line", "--timeout", "--if"), setOf("--once", "--main"))?.let { o ->
                val sig = o["--sig"]?.let { decodeTextRaw(it, true) }
                val cond = o["--if"]?.let { decodeTextRaw(it, true) }
                val line = if (o["--line"] == null) -1 else o["--line"]!!.toIntOrNull()?.takeIf { it >= 1 }
                val to = num(o["--timeout"], 0, 0, 600)
                if ((o["--sig"] != null && sig == null) || (o["--if"] != null && cond == null) || line == null || to == null) null
                else QueryRequest.Bp(pkg, "set", p[3], sig, line, "--once" in o, "--main" in o, to, cond ?: "")
            }
        "list" -> if (p.size == 3) QueryRequest.Bp(pkg, "list") else null
        "clear" -> if (p.size == 4) ivId(p[3])?.let { QueryRequest.Bp(pkg, "clear", id = it) } else null
        "resume" -> if (p.size in 4..5) parkRef(p[3])?.let { ref ->
            val mode = when (p.getOrNull(4)) { null -> 0; "into" -> 1; "over" -> 2; "out" -> 3; else -> -1 }
            if (mode < 0) null else QueryRequest.Bp(pkg, "resume", id = ref, mode = mode)
        } else null
        "frame" -> if (p.size == 5) parkRef(p[3])?.takeIf { it > 0 }?.let { ref -> p[4].toIntOrNull()?.takeIf { it in 0..255 }?.let { QueryRequest.Bp(pkg, "frame", id = ref, depth = it) } } else null
        "set-local" -> if (p.size == 7) parkRef(p[3])?.takeIf { it > 0 }?.let { ref ->
            val d = p[4].toIntOrNull()?.takeIf { it in 0..255 }; val slot = p[5].toIntOrNull()?.takeIf { it in 0..65535 }
            if (p[5].toIntOrNull() != null && slot == null) QueryRequest.Invalid("El slot debe estar entre 0 y 65535")
            else if (d == null || slot == null) null else withValue(p[6]) { QueryRequest.Bp(pkg, "set-local", id = ref, depth = d, slot = slot, value = it) }
        } else null
        "wait" -> opts(p, 3, setOf("--timeout"), emptySet())?.let { o -> num(o["--timeout"], 60, 1, 60)?.let { QueryRequest.Bp(pkg, "wait", timeoutS = it) } }
        else -> null
    }

    private fun parseRule(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "return", "arg" -> {
            val arg = p[2] == "arg"
            val at = if (arg) 5 else 4  // [3]=método; arg: [4]=n; después el valor
            if (p.size <= at || !METHOD_TOKEN.matches(p[3]) || '.' !in p[3]) null
            else opts(p, at + 1, setOf("--sig", "--if"), setOf("--once"))?.let { o ->
                val sig = o["--sig"]?.let { decodeTextRaw(it, true) }
                val cond = o["--if"]?.let { decodeTextRaw(it, true) }
                val n = if (arg) p[4].toIntOrNull()?.takeIf { it in 0..254 } else 0
                if ((o["--sig"] != null && sig == null) || (o["--if"] != null && cond == null) || n == null) null
                else withValue(p[at]) { QueryRequest.Rule(pkg, p[2], p[3], sig, n, it, cond ?: "", "--once" in o) }
            }
        }
        "list" -> if (p.size == 3) QueryRequest.Rule(pkg, "list") else null
        "clear" -> if (p.size == 4) ivId(p[3])?.let { QueryRequest.Rule(pkg, "clear", id = it) } else null
        else -> null
    }

    private fun parseNetRule(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "list" -> if (p.size == 3) QueryRequest.NetRule(pkg, "list") else null
        "clear" -> if (p.size == 4) ivId(p[3])?.let { QueryRequest.NetRule(pkg, "clear", id = it) } else null
        null -> null
        else -> if (p.size < 4) null else {
            // Método HTTP (o `*`, que viaja como %2A) y patrón; las cabeceras se repiten, así que se leen a mano.
            val method = if (p[2] == "*" || p[2] == "%2A") "" else p[2].takeIf { it.length <= 16 && it.all { c -> c in 'A'..'Z' } }
            val pattern = decodeTextRaw(p[3], true)
            var status = 200; var body: String? = null; var bodyLen = 0L; var once = false; var bad = method == null || pattern == null
            val headers = ArrayList<String>()
            var i = 4
            while (!bad && i < p.size) {
                val v = p.getOrNull(i + 1)
                when {
                    p[i] == "--once" -> { once = true; i++ }
                    p[i] == "--status" && v != null -> { status = v.toIntOrNull()?.takeIf { it in 100..599 } ?: 0; if (status == 0) bad = true; i += 2 }
                    p[i] == "--header" && v != null -> { val h = decodeTextRaw(v, true); if (h == null || ": " !in h) bad = true else headers += h; i += 2 }
                    p[i] == "--body" && v != null && body == null && bodyLen == 0L -> { body = decodeTextRaw(v, true); if (body == null) bad = true; i += 2 }
                    p[i] == "--body-len" && v != null && body == null && bodyLen == 0L -> { bodyLen = v.toLongOrNull()?.takeIf { it in 1..MAX_NET_BODY } ?: 0L; if (bodyLen == 0L) bad = true; i += 2 }
                    else -> bad = true
                }
            }
            if (bad) null else QueryRequest.NetRule(pkg, "add", method!!, pattern!!, status, headers, body, bodyLen, once)
        }
    }

    private fun parseIv(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "status", "undo-all" -> if (p.size == 3) QueryRequest.Iv(pkg, p[2]) else null
        "allow" -> if (p.size == 4 && (p[3] == "on" || p[3] == "off")) QueryRequest.Iv(pkg, "allow", on = p[3] == "on") else null
        "log" -> opts(p, 3, setOf("--session", "--after", "--limit"), emptySet())?.let { o ->
            val (ok, sid) = sessionOf(o["--session"])
            val after = if (o["--after"] == null) 0L else o["--after"]!!.toLongOrNull()?.takeIf { it >= 0 }
            val limit = num(o["--limit"], 200, 1, 1000)
            if (!ok || after == null || limit == null) null else QueryRequest.Iv(pkg, "log", sid, after, limit)
        }
        else -> null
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
            p[0] == "bp" -> parseBp(pkg, p)
            p[0] == "rule" -> parseRule(pkg, p)
            p[0] == "net-rule" -> parseNetRule(pkg, p)
            p[0] == "iv" -> parseIv(pkg, p)
            else -> parseMemory(p[0], pkg, p)
        }
    }

    fun ok(json: ByteArray): ByteArray = "ok ${json.size}\n".toByteArray() + json

    fun err(msg: String): ByteArray = "err ${msg.replace('\n', ' ').replace('\r', ' ')}\n".toByteArray()
}
