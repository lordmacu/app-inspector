package com.lordmacu.inspector.memory

import com.lordmacu.inspector.capture.Capture
import com.lordmacu.inspector.capture.CaptureRow
import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.util.TextCut
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue
import java.util.Locale

/**
 * JSON de las consultas de memoria de la PC. Todo lo que recibe ya trae nombres reales (lo traduce [MemoryRepo]), salvo las
 * copias de capturas, que se guardan crudas: ahí [cls] pasa cada nombre por el mapping de la sesión. Los hashes van con signo
 * (como en `follow`); dentro de `Clase@hash` van en hexadecimal, que es lo que acepta `object`.
 */
object MemoryJson {
    private fun ms(ns: Long) = String.format(Locale.ROOT, "%.1f", ns / 1e6)
    private fun hex(h: Int) = Integer.toHexString(h)
    /** `"hash":n,"hashHex":"1a2b"`: el hex es lo que acepta `object Clase@hash`. */
    private fun hashes(h: Int) = "\"hash\":$h,\"hashHex\":\"${hex(h)}\""
    private fun num(d: Double) = if (d.isNaN() || d.isInfinite()) Json.quote(d.toString()) else d.toString()

    /** Valor suelto: números y booleanos tal cual, cadenas escapadas, objetos `"Clase@hash"`, arreglos `"Clase[n]@hash"`. */
    fun value(v: WireValue, cls: (String) -> String = { it }): String = when (v) {
        WireValue.Void, WireValue.Null -> "null"
        is WireValue.IntV -> v.v.toString()
        is WireValue.LongV -> v.v.toString()
        is WireValue.FloatV -> if (v.v.isNaN() || v.v.isInfinite()) Json.quote(v.v.toString()) else v.v.toString()
        is WireValue.DoubleV -> num(v.v)
        is WireValue.BoolV -> v.v.toString()
        is WireValue.CharV -> Json.quote(v.v.toString())
        is WireValue.Str -> Json.quote(v.text)
        is WireValue.Obj -> Json.quote(cls(v.classSig) + "@" + hex(v.hash))
        is WireValue.Arr -> Json.quote(cls(v.classSig) + "[" + v.length + "]@" + hex(v.hash))
        is WireValue.Boxed -> value(v.value, cls)
        WireValue.Unreadable -> Json.quote("<ilegible>")
        is WireValue.Bytes -> Json.quote(TextFormat.value(v))
    }

    private fun fields(fs: List<HeapField>) =
        fs.joinToString(",", "[", "]") { "{\"name\":${Json.quote(it.name)},\"type\":${Json.quote(it.type)},\"value\":${value(it.value)}}" }

    /** `{"handle","class","hash","size","arrayLen"?,"from"?,"fields":[…]}`. */
    fun obj(o: AgentMessage.HeapObject): String =
        "{\"handle\":${o.handle},\"class\":${Json.quote(o.classSig)},${hashes(o.hash)},\"size\":${o.size}" +
            (o.arrayLen?.let { ",\"arrayLen\":$it,\"from\":${o.from}" } ?: "") + ",\"fields\":${fields(o.fields)}}"

    fun histo(sessionId: Long, pauseNs: Long, objects: Long, bytes: Long, rows: List<HistoRow>): String =
        "{\"sessionId\":$sessionId,\"pauseMs\":${ms(pauseNs)},\"objects\":$objects,\"bytes\":$bytes,\"classes\":${classes(rows)}}"

    private fun classes(rows: List<HistoRow>) =
        rows.joinToString(",", "[", "]") { "{\"class\":${Json.quote(it.classSig)},\"count\":${it.count},\"bytes\":${it.bytes}}" }

    fun heap(sessionId: Long, cls: String, r: FindResult<AgentMessage.HeapObject>): String =
        "{\"sessionId\":$sessionId,\"class\":${Json.quote(cls)},\"pauseMs\":${ms(r.pauseNs)},\"total\":${r.total},\"truncated\":${r.truncated}," +
            "\"objects\":${r.objects.joinToString(",", "[", "]") { obj(it) }}}"

    /** Un objeto abierto (mismo formato que un elemento de `heap`) con `sessionId`, `pauseMs` y `truncated`. */
    fun opened(sessionId: Long, o: AgentMessage.HeapObject, truncated: Boolean, pauseNs: Long): String =
        "{\"sessionId\":$sessionId,\"pauseMs\":${ms(pauseNs)},\"truncated\":$truncated,\"object\":${obj(o)}}"

    private val KINDS = listOf("field", "jni-global", "system-class", "thread", "stack-local", "monitor", "other")

    private fun ref(r: HeapRef) =
        "{\"kind\":${Json.quote(KINDS.getOrElse(r.kind) { "other" })},\"handle\":${r.handle},\"class\":${Json.quote(r.classSig)},${hashes(r.hash)},\"via\":${Json.quote(r.via)}}"

    fun refs(sessionId: Long, refs: List<HeapRef>, truncated: Boolean, pauseNs: Long): String =
        "{\"sessionId\":$sessionId,\"pauseMs\":${ms(pauseNs)},\"truncated\":$truncated,\"refs\":${refs.joinToString(",", "[", "]") { ref(it) }}}"

    private val KIND_NAMES = listOf("string", "bytes", "chars", "array")
    private const val HEXD = "0123456789abcdef"
    private fun hexOf(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) { val v = x.toInt() and 0xff; sb.append(HEXD[v ushr 4]).append(HEXD[v and 15]) }
        return sb.toString()
    }

    /**
     * Un trozo de un handle (HANDLE_BYTES). [enc] null = text para String/char[], hex para byte[]/arreglo primitivo.
     * `chunk` rinde los bytes del trozo: text (utf-8, o utf-16le si kind=chars), hex o base64. `more` = quedan bytes.
     */
    fun handleRead(sessionId: Long, handle: Long, m: AgentMessage.HandleBytes, enc: String?): String {
        val kind = KIND_NAMES.getOrElse(m.kind) { "bytes" }
        val encoding = enc ?: if (m.kind == 0 || m.kind == 2) "text" else "hex"
        val text = encoding != "hex" && encoding != "base64"
        // En text el trozo no parte caracteres: acaba antes del último incompleto (len lo dice, el siguiente lo trae entero)
        // y un char[] pedido desde un offset impar empieza en la unidad siguiente.
        val from = if (text && m.kind == 2 && m.off % 2 == 1L) 1 else 0
        val to = when {
            !text || m.off + m.data.size >= m.total -> m.data.size
            // trozo de 2 bytes desde offset impar: no hay unidad entera; se vacía (el offset avanza y el siguiente pedido queda alineado)
            m.kind == 2 -> TextCut.utf16leEnd(m.data, from, m.data.size).let { if (from == 1 && (it - from) % 2 != 0) it - 1 else it }
            else -> TextCut.utf8End(m.data, from, m.data.size)
        }
        val data = if (from == 0 && to == m.data.size) m.data else m.data.copyOfRange(from, maxOf(from, to))
        val off = m.off + from
        val chunk = when (encoding) {
            "hex" -> hexOf(data)
            "base64" -> java.util.Base64.getEncoder().encodeToString(data)
            else -> String(data, if (m.kind == 2) Charsets.UTF_16LE else Charsets.UTF_8)
        }
        val more = off + data.size < m.total
        return "{\"sessionId\":$sessionId,\"handle\":$handle,\"total\":${m.total},\"offset\":$off," +
            "\"len\":${data.size},\"kind\":${Json.quote(kind)},\"encoding\":${Json.quote(encoding)}," +
            "\"chunk\":${Json.quote(chunk)},\"more\":$more}"
    }

    /** `initialized`: bit 4 del estado de clase, que el agente deja en `size`. */
    fun statics(sessionId: Long, views: List<AgentMessage.HeapObject>, truncated: Boolean, pauseNs: Long): String =
        "{\"sessionId\":$sessionId,\"pauseMs\":${ms(pauseNs)},\"truncated\":$truncated,\"classes\":" + views.joinToString(",", "[", "]") {
            "{\"class\":${Json.quote(it.classSig)},\"handle\":${it.handle},\"initialized\":${it.size and 4L != 0L},\"fields\":${fields(it.fields)}}"
        } + "}"

    /** `Clase.método(línea)`; sin línea, `(pc N)` si hay pc, y si no solo `Clase.método`. */
    fun frame(f: AllocFrame): String {
        val c = if (f.cls.startsWith("L") && f.cls.endsWith(";")) f.cls.drop(1).dropLast(1).replace('/', '.') else f.cls
        return c + "." + f.method + when {
            f.line > 0 -> "(${f.line})"
            f.pc >= 0 -> "(pc ${f.pc})"
            else -> ""
        }
    }

    fun alloc(sessionId: Long, r: AllocRun): String =
        "{\"sessionId\":$sessionId,\"durationMs\":${r.durationNs / 1_000_000},\"sampleEvery\":${r.sampleEvery}," +
            "\"total\":{\"count\":${r.totalCount},\"bytes\":${r.totalBytes}},\"sampled\":${r.sampled},\"lost\":${r.lost}," +
            "\"classes\":${classes(r.classes)},\"sites\":" + r.sites.joinToString(",", "[", "]") { s ->
                "{\"class\":${Json.quote(s.classSig)},\"count\":${s.count},\"bytes\":${s.bytes},\"frames\":${s.frames.joinToString(",", "[", "]") { Json.quote(frame(it)) }}}"
            } + "}"

    private fun kind(h: TextHit) = when (h.obj.classSig) {
        "java.lang.String", "Ljava/lang/String;" -> "string"
        "[C" -> "char[]"
        "[B" -> "byte[]"
        else -> h.obj.classSig
    }

    /** `offset` = posición de la coincidencia en el texto entero (campo "(posición)") o, sin ella, dentro del extracto. */
    fun textHit(h: TextHit): String {
        val pos = (h.obj.fields.firstOrNull { it.name == "(posición)" }?.value as? WireValue.IntV)?.v
        return "{\"handle\":${h.obj.handle},\"class\":${Json.quote(h.obj.classSig)},\"kind\":${Json.quote(kind(h))}," +
            "\"offset\":${pos ?: (h.obj.from + h.start)},\"excerpt\":${Json.quote(h.text)}," +
            "\"retainers\":${h.retainers.joinToString(",", "[", "]") { ref(it) }}}"
    }

    fun text(sessionId: Long, s: TextSearch): String =
        "{\"sessionId\":$sessionId,\"pauseMs\":${ms(s.pauseNs)},\"total\":${s.total},\"truncated\":${s.truncated}," +
            (if (s.truncated && s.scannedTo > 0) "\"scannedTo\":${s.scannedTo}," else "") +
            "\"hits\":${s.hits.joinToString(",", "[", "]") { textHit(it) }}}"

    /**
     * Una copia de captura: `{"step","flags","truncated","root":{"class","hash","fields":{…}}}`. Un nodo ya visto sale como
     * `{"$ref":"<ruta>"}` (ciclos y compartidos); un objeto sin copiar como `{"class","hash","notCopied":true}`.
     */
    fun copy(c: ObjCopy, cls: (String) -> String = { it }): String {
        val seen = HashMap<Int, String>()
        fun notCopied(v: WireValue): String? = when (v) {
            is WireValue.Obj -> "{\"class\":${Json.quote(cls(v.classSig))},${hashes(v.hash)},\"notCopied\":true}"
            is WireValue.Arr -> "{\"class\":${Json.quote(cls(v.classSig))},${hashes(v.hash)},\"notCopied\":true}"
            else -> null
        }
        // En una copia de captura el byte[] se rinde ENTERO en base64 (no el preview de 32 B de value()): es lo único que
        // permite reconstruir un HMAC/firma (clave + datos + salida ya capturados). shortcut: el agente topa data en 16 KiB
        // (totalLen dice el tamaño real); si hiciera falta más habría que exponer el límite de captura.
        fun copyValue(v: WireValue): String = if (v is WireValue.Bytes)
            "{\"bytes\":${Json.quote(java.util.Base64.getEncoder().encodeToString(v.data))},\"len\":${v.data.size},\"totalLen\":${v.totalLen},\"truncated\":${v.truncated}}"
            else value(v) { s -> cls(s) }
        fun node(i: Int, path: String): String {
            seen[i]?.let { return "{\"\$ref\":${Json.quote(it)}}" }
            val n: CopyNode = c.nodes.getOrNull(i) ?: return "{\"notCopied\":true}"
            seen[i] = path
            val fs = n.fields.joinToString(",") { f ->
                val v = f.child?.let { node(it, "$path.${f.name}") } ?: notCopied(f.value) ?: copyValue(f.value)
                "${Json.quote(f.name)}:$v"
            }
            return "{\"class\":${Json.quote(cls(n.classSig))},${hashes(n.hash)}" +
                (n.arrayLen?.let { ",\"length\":$it" } ?: "") + ",\"fields\":{$fs}}"
        }
        val root = c.rootNode?.let { node(it, c.step) } ?: notCopied(c.root) ?: copyValue(c.root)
        return "{\"step\":${Json.quote(c.step)},\"flags\":${c.flags},\"truncated\":${c.truncated},\"root\":$root}"
    }

    private fun phaseName(p: Int) = if (p == 1) "return" else "entry"

    private fun captureRow(r: CaptureRow) =
        "{\"id\":${r.id},\"ts\":${r.ts},\"tid\":${r.tid},\"method\":${Json.quote(r.name)},\"sig\":${Json.quote(r.sig)},\"phase\":${Json.quote(phaseName(r.phase))}," +
            "\"omitted\":${r.omitted},\"truncated\":${r.truncated},\"summary\":${Json.quote(r.summary)}}"

    /** `count` = filas de ESTA página. [next] = id con el que pedir la página siguiente (null si ya no hay más); truncated = la página llegó llena. */
    fun captures(sessionId: Long, rows: List<CaptureRow>, limit: Int, unverifiedHooks: Set<String> = emptySet()): String =
        "{\"sessionId\":$sessionId,\"count\":${rows.size},\"truncated\":${rows.size >= limit},\"next\":${if (rows.size >= limit) rows.last().id else "null"}," +
            "\"captures\":${rows.joinToString(",", "[", "]") { captureRow(it) }}" +
            (if (unverifiedHooks.isEmpty()) "" else ",\"unverifiedHooks\":${unverifiedHooks.joinToString(",", "[", "]") { Json.quote(it) }}") + "}"

    /** Una captura con sus copias (nombres ya reales). */
    fun captureGet(sessionId: Long, c: Capture): String {
        val r = c.row
        return "{\"sessionId\":$sessionId,\"id\":${r.id},\"ts\":${r.ts},\"tid\":${r.tid},\"method\":${Json.quote(r.name)},\"sig\":${Json.quote(r.sig)}," +
            "\"phase\":${Json.quote(phaseName(r.phase))},\"omitted\":${r.omitted},\"truncated\":${r.truncated}," +
            (c.stack?.let { s -> "\"stack\":${s.joinToString(",", "[", "]") { Json.quote(it) }}," } ?: "") +
            "\"copies\":${c.copies.joinToString(",", "[", "]") { copy(it) }}}"
    }

    private fun sha256(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b)
    private fun hexBytes(b: ByteArray) = b.joinToString("") { String.format(Locale.ROOT, "%02x", it) }

    /** byte[] resumido: las claves evitan `hex/bytes/data` para que compact pueda recortar; con [withBytes] suma `bytes` (b64) como capture-get. */
    private fun opBytes(v: WireValue.Bytes, withBytes: Boolean): String =
        "{\"len\":${v.data.size},\"totalLen\":${v.totalLen},\"truncated\":${v.truncated},\"sha256\":\"${hexBytes(sha256(v.data)).take(16)}\"," +
            "\"head\":\"${hexBytes(v.data.copyOf(minOf(32, v.data.size)))}\"" +
            (if (withBytes) ",\"bytes\":${Json.quote(java.util.Base64.getEncoder().encodeToString(v.data))}" else "") + "}"

    private fun opValue(c: ObjCopy, withBytes: Boolean) = (c.root as? WireValue.Bytes)?.let { opBytes(it, withBytes) } ?: value(c.root)

    private fun opStep(s: com.lordmacu.inspector.capture.CaptureOps.Step, withBytes: Boolean) =
        "{\"id\":${s.id}" + (s.retId?.let { ",\"retId\":$it" } ?: "") + ",\"method\":${Json.quote(s.method)},\"sig\":${Json.quote(s.sig)}" +
            (if (s.nested) ",\"nested\":true" else "") + (if (s.noReturn) ",\"noReturn\":true" else "") +
            ",\"args\":${s.args.joinToString(",", "[", "]") { opValue(it, withBytes) }}" +
            (s.ret?.let { ",\"ret\":${opValue(it, withBytes)}" } ?: "") + "}"

    private fun op(o: com.lordmacu.inspector.capture.CaptureOps.Op, withBytes: Boolean): String {
        val max = com.lordmacu.inspector.capture.CaptureOps.MAX_STEPS
        fun opt(name: String, v: WireValue.Bytes?) = v?.let { ",\"$name\":${opBytes(it, withBytes)}" } ?: ""
        return "{\"id\":${o.id},\"endId\":${o.endId},\"class\":${Json.quote(o.cls)},${hashes(o.hash)},\"tid\":${o.tid},\"open\":${o.open}" +
            (if (o.partial) ",\"partial\":true" else "") + (if (o.inputIncomplete) ",\"inputIncomplete\":true" else "") + (o.algorithm?.let { ",\"algorithm\":${Json.quote(it)}" } ?: "") +
            ",\"steps\":${o.steps.take(max).joinToString(",", "[", "]") { opStep(it, withBytes) }},\"moreSteps\":${maxOf(0, o.steps.size - max)}" +
            opt("input", o.input) + opt("output", o.output) + opt("key", o.key) + opt("iv", o.iv) + "}"
    }

    /** Operaciones crypto agrupadas por instancia (ver [com.lordmacu.inspector.capture.CaptureOps]). */
    fun captureOps(sessionId: Long, r: com.lordmacu.inspector.capture.CaptureOps.Result, withBytes: Boolean): String =
        "{\"sessionId\":$sessionId,\"count\":${r.ops.size},\"truncated\":${r.truncated},\"next\":${r.scannedTo},\"scannedTo\":${r.scannedTo}," +
            "\"ops\":${r.ops.joinToString(",", "[", "]") { op(it, withBytes) }}," +
            "\"orphans\":${r.orphans.take(com.lordmacu.inspector.capture.CaptureOps.MAX_ORPHANS).joinToString(",", "[", "]") {
                "{\"id\":${it.id},\"method\":${Json.quote(it.method)},\"reason\":${Json.quote(it.reason)}}" }}}"
}
