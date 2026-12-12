package com.lordmacu.inspector.api

import com.lordmacu.inspector.memory.MemoryJson
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.util.Json
import java.util.Base64
import java.util.Locale

/** JSON de los comandos de la API: claves en inglés, mensajes en español, todo acotado con [Compact]. */
object ApiJson {
    private fun ms(ns: Long) = String.format(Locale.ROOT, "%.1f", ns / 1e6)

    private fun text(s: String?, max: Int = Compact.MAX_TEXT): String {
        if (s == null) return "null"
        return Json.quote(Compact.text(s, max).first)
    }

    // kDumpCap del agente (16 KiB) + las comillas que pone TextFormat.value: un volcado nhook llega entero (los escalares tras un deref no se pierden)
    private const val NHOOK_TEXT = 16 * 1024 + 2

    /** `{"seq","ts","tid","thread","kind","depth","method","args","ret","threw"}`; los valores van como texto recortado a [Compact.MAX_TEXT]. */
    fun traceRow(
        seq: Long, ts: Long, tid: Int, thread: String, kind: String, depth: Int, method: String,
        args: List<String>?, ret: String?, threw: Boolean, sig: String? = null,
    ): String {
        val cut = (args?.any { Compact.text(it).second } == true) || (ret != null && Compact.text(ret).second)
        return "{\"seq\":$seq,\"ts\":$ts,\"tid\":$tid,\"thread\":${Json.quote(thread)},\"kind\":${Json.quote(kind)},\"depth\":$depth," +
            "\"method\":${Json.quote(method)},\"args\":${args?.joinToString(",", "[", "]") { text(it) } ?: "null"}," +
            "\"ret\":${text(ret)},\"threw\":$threw" + (if (sig != null) ",\"sig\":${Json.quote(sig)}" else "") + (if (cut) ",\"cut\":true" else "") + "}"
    }

    /** [methods] (ya en JSON) solo con `--match`: los que casan, con su firma; [methodsTotal] cuántos hay en total. */
    fun trace(rows: List<String>, next: Long, truncated: Boolean, methods: List<String>? = null, methodsTotal: Int = 0): String =
        (if (methods == null) "{" else "{\"methods\":${methods.joinToString(",", "[", "]")},\"methodsTotal\":$methodsTotal,") + "\"events\":${rows.joinToString(",", "[", "]")},\"next\":$next,\"truncated\":$truncated}"

    // [dir] "req"/"resp" solo para eventos memcap (de la fase del gancho): deja filtrar "solo peticiones" sin re-parsear el texto.
    fun eventRow(seq: Long, ts: Long, tid: Int, category: String, name: String, text: String, dir: String? = null): String =
        "{\"seq\":$seq,\"ts\":$ts,\"tid\":$tid,\"category\":${Json.quote(category)},\"name\":${Json.quote(name)}," +
            (if (dir != null) "\"dir\":${Json.quote(dir)}," else "") +
            "\"text\":${text(text, if (category == "nhook" || category == "memcap") NHOOK_TEXT else Compact.MAX_TEXT)}}"

    fun events(rows: List<String>, next: Long): String = "{\"events\":${rows.joinToString(",", "[", "]")},\"next\":$next}"

    fun netRow(id: Long, e: HttpExchange): String =
        "{\"id\":$id,\"method\":${Json.quote(e.method)},\"url\":${text(e.url)},\"status\":${e.status},\"protocol\":${Json.quote(e.protocol)}," +
            "\"reqBytes\":${e.reqBody.size},\"respBytes\":${e.respBody.size},\"ms\":${ms(e.endTs - e.startTs)},\"modified\":false,\"cut\":${e.truncated}}"

    fun nets(rows: List<String>, next: Long): String = "{\"requests\":${rows.joinToString(",", "[", "]")},\"next\":$next}"

    // Valor hasta MAX_HEADER (4096), no MAX_TEXT (512): una cabecera entera (token, SPKI) no debe quedar clipada a 512.
    private fun headerText(s: String?): String = if (s == null) "null" else Json.quote(Compact.text(s, Compact.MAX_HEADER).first)

    private fun headers(h: List<Pair<String, String>>) =
        h.take(100).joinToString(",", "[", "]") { "{\"name\":${Json.quote(it.first)},\"value\":${headerText(it.second)}}" }

    /** Cuerpo acotado a [max] bytes: texto UTF-8, o base64 si parece binario. Devuelve (JSON de los campos, ¿recortado?). */
    internal fun body(bytes: ByteArray, decoded: String?, max: Int): Pair<String, Boolean> {
        if (decoded != null) {
            val raw = decoded.toByteArray(Charsets.UTF_8)
            val cut = raw.size > max
            val t = if (cut) String(raw, 0, max, Charsets.UTF_8) else decoded
            return "\"body\":${Json.quote(t)},\"encoding\":\"decoded\",\"bodyBytes\":${raw.size}" to cut
        }
        val n = minOf(bytes.size, max)
        val cut = bytes.size > max
        val binary = (0 until minOf(n, 512)).any { i -> val b = bytes[i].toInt() and 0xFF; b == 0 || (b < 0x20 && b != 9 && b != 10 && b != 13) }
        val b = if (binary) "\"body\":${Json.quote(Base64.getEncoder().encodeToString(bytes.copyOf(n)))},\"encoding\":\"base64\""
        else "\"body\":${Json.quote(String(bytes, 0, n, Charsets.UTF_8))},\"encoding\":\"utf8\""
        return "$b,\"bodyBytes\":${bytes.size}" to cut
    }

    /** Cabeceras y cuerpos ya decodificados; cada cuerpo con tope [maxBody] bytes (por defecto [Compact.MAX_BODY]). */
    fun netGet(id: Long, e: HttpExchange, maxBody: Int = Compact.MAX_BODY): String {
        val (rq, rqCut) = body(e.reqBody, e.reqDecoded, maxBody)
        val (rs, rsCut) = body(e.respBody, e.respDecoded, maxBody)
        return "{\"id\":$id,\"method\":${Json.quote(e.method)},\"url\":${text(e.url)},\"status\":${e.status},\"protocol\":${Json.quote(e.protocol)}," +
            "\"ms\":${ms(e.endTs - e.startTs)},\"modified\":false," +
            "\"request\":{\"headers\":${headers(e.reqHeaders)},$rq,\"truncated\":$rqCut}," +
            "\"response\":{\"headers\":${headers(e.respHeaders)},$rs,\"truncated\":$rsCut}," +
            "\"truncated\":${rqCut || rsCut || e.truncated}}"
    }

    /** `{"type","value","handle"}`; `handle` null si no es un objeto. */
    fun get(o: GetOut, cls: (String) -> String): String =
        "{\"type\":${Json.quote(o.type)},\"value\":${MemoryJson.value(o.value, cls)},\"handle\":${if (o.handle > 0) o.handle else "null"}}"

    const val MAX_METHODS = 500

    /** Hasta [MAX_METHODS] métodos; [realSig] pasa la firma a nombres reales. */
    fun methods(list: List<Candidate>, realSig: (String) -> String = { it }): String =
        list.take(MAX_METHODS).joinToString(",", "{\"methods\":[", "],\"truncated\":${list.size > MAX_METHODS}}") {
            "{\"name\":${Json.quote(it.name)},\"sig\":${Json.quote(realSig(it.sig))},\"static\":${it.isStatic},\"real\":${Json.quote(it.realName)}}"
        }

    fun call(o: CallOut, cls: (String) -> String): String =
        "{\"status\":${Json.quote(o.status)},\"value\":${MemoryJson.value(o.value, cls)},\"handle\":${if (o.handle > 0) o.handle else "null"}," +
            "\"exception\":${if (o.excClass == null) "null" else "{\"class\":${Json.quote(o.excClass)},\"message\":${text(o.excMessage ?: "")}}"}," +
            "\"ms\":${String.format(Locale.ROOT, "%.1f", o.ms)}" + (o.note?.let { ",\"note\":${Json.quote(it)}" } ?: "") + "}"
}
