package com.lordmacu.inspector.memory

import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.wire.NativeModule
import java.util.Locale

/** Memoria nativa (solo lectura): resolver `módulo+0xOFF` con la lista de MODULES, y dar formato hex + ascii. */
object NativeMem {
    /** `módulo+0xOFF` (null si [spec] es una dirección absoluta `0xADDR`): módulo y offset. */
    fun parseModuleOffset(spec: String): Pair<String, Long>? {
        val i = spec.lastIndexOf("+0x")
        if (i <= 0) return null
        val off = spec.substring(i + 3).toLongOrNull(16) ?: return null
        return spec.substring(0, i) to off
    }

    /** true si el módulo cargado en [path] casa [spec]: sin `/`, basename exacto; con `/`, sufijo de la ruta completa
     *  (igual que moduleMatches del agente; una ruta parcial desambigua dos módulos con el mismo nombre). */
    fun moduleMatches(path: String, spec: String): Boolean =
        if (spec.isEmpty()) false
        else if ('/' !in spec) path.substringAfterLast('/') == spec
        else path == spec || (path.endsWith(spec) && (spec[0] == '/' || path[path.length - spec.length - 1].let { it == '/' || it == '.' }))  // el sufijo empieza en frontera ('/' o '.' de com.android.x), no a mitad de nombre

    /** Dirección absoluta a leer: [spec] = `0xADDR` o `módulo+0xOFF` (el módulo por nombre de archivo o ruta parcial con `/`). */
    fun resolve(spec: String, modules: () -> List<NativeModule>): Long {
        val mo = parseModuleOffset(spec)
        if (mo == null) return spec.removePrefix("0x").toULongOrNull(16)?.toLong() ?: throw IllegalArgumentException("dirección inválida: $spec")
        val m = modules().filter { moduleMatches(it.path, mo.first) }.minByOrNull { it.base }
            ?: throw IllegalArgumentException("módulo no cargado: ${mo.first} (usa modules para ver la lista)")
        return m.base + mo.second
    }

    /** Módulo que contiene [addr] y el offset dentro de él, o null. */
    fun locate(addr: Long, modules: List<NativeModule>): Pair<NativeModule, Long>? =
        modules.firstOrNull { addr.toULong() >= it.base.toULong() && addr.toULong() - it.base.toULong() < it.size.toULong() }
            ?.let { it to addr - it.base }

    private fun pidJ(pid: Int?) = if (pid == null) "" else "\"pid\":$pid,"

    fun hex(a: Long) = "0x" + java.lang.Long.toHexString(a)

    fun hexDump(d: ByteArray) = d.joinToString(" ") { "%02x".format(Locale.ROOT, it) }
    fun ascii(d: ByteArray) = String(CharArray(d.size) { val c = d[it].toInt() and 0xFF; if (c in 0x20..0x7e) c.toChar() else '.' })

    /** Patrón en hex (`0x` opcional, espacios ignorados): bytes, o null si no son pares de dígitos hex. */
    fun parseHex(s: String): ByteArray? {
        val h = s.removePrefix("0x").filterNot { it.isWhitespace() }
        if (h.isEmpty() || h.length % 2 != 0 || h.any { Character.digit(it, 16) < 0 }) return null
        return ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun findJson(sessionId: Long?, r: com.lordmacu.inspector.wire.AgentMessage.NativeHits, mods: List<NativeModule>, pid: Int? = null) =
        "{\"sessionId\":$sessionId,${pidJ(pid)}\"truncated\":${r.truncated},\"scannedBytes\":${r.scanned},\"scannedTo\":${if (r.scannedTo != 0L) "\"${hex(r.scannedTo)}\"" else "null"},\"hits\":" + r.hits.joinToString(",", "[", "]") {
            "{\"module\":${locate(it.address, mods)?.let { m -> Json.quote(m.first.name + "+" + hex(m.second)) } ?: "null"}," +
                "\"address\":\"${hex(it.address)}\",\"patternOffset\":${it.patOff},\"hex\":\"${hexDump(it.ctx)}\",\"ascii\":${Json.quote(ascii(it.ctx))}}"
        } + "}"

    /** native-read --b64: solo la dirección y los bytes en base64 (sin hex ni ascii), para bajar un dex entero. */
    fun readB64Json(addr: Long, data: ByteArray, pid: Int? = null) =
        "{${pidJ(pid)}\"address\":\"${hex(addr)}\",\"length\":${data.size},\"b64\":\"${java.util.Base64.getEncoder().encodeToString(data)}\"}"

    /** dex-scan: [nextFrom] = desde donde seguir si [truncated]; flags bit0 checksumOk, bit1 fileBacked; ver 0 = cdex. */
    fun dexJson(sessionId: Long, r: com.lordmacu.inspector.wire.AgentMessage.DexHits) =
        "{\"sessionId\":$sessionId,\"truncated\":${r.truncated},\"scannedBytes\":${r.scanned},\"nextFrom\":\"${hex(r.nextFrom)}\",\"dex\":" + r.hits.joinToString(",", "[", "]") {
            "{\"address\":\"${hex(it.address)}\",\"size\":${it.size},\"version\":${it.ver},\"checksumOk\":${it.flags and 1 != 0},\"fileBacked\":${it.flags and 2 != 0},\"region\":${Json.quote(it.region)}}"
        } + "}"

    fun modulesJson(sessionId: Long?, mods: List<NativeModule>, pid: Int? = null) =
        "{\"sessionId\":$sessionId,${pidJ(pid)}\"modules\":" + mods.joinToString(",", "[", "]") {
            "{\"name\":${Json.quote(it.name)},\"base\":\"${hex(it.base)}\",\"size\":${it.size},\"path\":${Json.quote(it.path)}}"
        } + "}"

    /** --annotated lee por reflexión las anotaciones de TODAS las clases de la app (case o no): ART resuelve sus valores al leerlas. */
    const val ANN_NOTE = "Lectura por reflexion, no es de solo lectura pura: ART resuelve los valores de las anotaciones de TODAS las clases de la app al leerlas, asi que un valor enum o Class carga e inicializa ese tipo (corre su <clinit>, codigo de la app). Solo retencion RUNTIME. Texto = toString de la anotacion recortado a 256 B."
    private val ANN_KINDS = listOf("class", "method", "field", "parameter", "omitted", "incomplete", "error")

    /** inspector_classes: [total] = coincidencias desde `from` en adelante (aunque la lista se recorte por el tope); [scannedTo]/[truncated] para paginar con --from. */
    fun classesJson(sessionId: Long, r: com.lordmacu.inspector.wire.AgentMessage.ClassList, annotated: Boolean = false) =
        "{\"sessionId\":$sessionId,\"truncated\":${r.truncated},\"total\":${r.total},\"scannedTo\":${r.scannedTo}" +
            (if (r.nativeSkipped > 0) ",\"nativeSkipped\":${r.nativeSkipped}" else "") + ",\"classes\":" +
            r.classes.withIndex().joinToString(",", "[", "]") { (idx, c) ->
                "{\"class\":${Json.quote(c.cls)},\"super\":${Json.quote(c.superName)},\"interfaces\":" +
                    c.interfaces.joinToString(",", "[", "]") { Json.quote(it) } +
                    ",\"methods\":" + c.methods.joinToString(",", "[", "]") { "{\"name\":${Json.quote(it.name)},\"sig\":${Json.quote(it.sig)}}" } +
                    (if (r.annotations.isEmpty()) "" else ",\"annotations\":" + r.annotations.filter { a -> a.hit == idx }.joinToString(",", "[", "]") { a ->
                        "{\"member\":${Json.quote(a.member)},\"kind\":\"${ANN_KINDS.getOrElse(a.kind) { "?" }}\",\"text\":${Json.quote(a.text)}}" }) + "}"
            } + (if (annotated) ",\"note\":${Json.quote(ANN_NOTE)}" else "") + "}"

    fun readJson(sessionId: Long?, addr: Long, data: ByteArray, at: Pair<NativeModule, Long>?, pid: Int? = null) =
        "{\"sessionId\":$sessionId,${pidJ(pid)}\"address\":\"${hex(addr)}\",\"length\":${data.size}," +
            "\"module\":${at?.let { Json.quote(it.first.name + "+" + hex(it.second)) } ?: "null"}," +
            "\"hex\":\"${hexDump(data)}\",\"ascii\":${Json.quote(ascii(data))}}"

    /** Resultado de `native-hook set`: la ranura, la dirección y dónde quedó; los disparos salen por `events --category nhook`. */
    fun hookSetJson(sessionId: Long, id: Int, address: String, where: String, outOfLimit: Int = 0) =
        "{\"sessionId\":$sessionId,\"id\":$id,\"address\":${Json.quote(address)},\"where\":${Json.quote(where)},\"category\":\"nhook\"," +
            "\"applied\":\"now\",\"outOfLimit\":$outOfLimit}"

    /** `set` sin sesión viva: el gancho queda guardado y se arma al relanzar la app. */
    fun hookSavedJson(outOfLimit: Int) =
        "{\"sessionId\":null,\"id\":null,\"address\":null,\"where\":null,\"category\":\"nhook\"," +
            "\"applied\":\"relaunch\",\"status\":\"guardado (se aplica al relanzar la app)\",\"outOfLimit\":$outOfLimit}"

    fun hookListJson(sessionId: Long, hooks: List<com.lordmacu.inspector.wire.NativeHook>) =
        "{\"sessionId\":$sessionId,\"hooks\":" + hooks.joinToString(",", "[", "]") {
            "{\"id\":${it.id},\"address\":\"${hex(it.addr)}\",\"where\":${Json.quote(it.desc)},\"dump\":${Json.quote(it.dump)},\"hits\":${it.hits}}"
        } + "}"

    fun hookClearJson(sessionId: Long, cleared: Int) = "{\"sessionId\":$sessionId,\"cleared\":$cleared}"
}
