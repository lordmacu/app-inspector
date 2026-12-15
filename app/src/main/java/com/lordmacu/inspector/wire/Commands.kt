package com.lordmacu.inspector.wire

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Commands {
    fun start() = frame(0x81)
    fun stop() = frame(0x82)

    fun filters(include: List<String>, exclude: List<String>): ByteArray {
        val p = ByteArrayOutputStream()
        p.strList(include); p.strList(exclude)
        return frame(0x83, p.toByteArray())
    }

    /**
     * HOOKS_ADD (v3): `u32 reqId, u16 n, str × n` (líneas de la gramática de ganchos, https://lordmacu.github.io/app-inspector/guias/protocolo/). El agente
     * contesta con un [AgentMessage.HooksResult] del mismo [reqId]. Solo a agentes con `HELLO.version >= 3`.
     */
    fun hooksAdd(reqId: Int, lines: List<String>): ByteArray {
        require(reqId != 0) { "reqId 0 está reservado" }
        require(lines.size <= 0xFFFF) { "demasiadas líneas: ${lines.size}" }
        val p = ByteArrayOutputStream()
        p.write(le(4) { putInt(reqId) })
        p.strList(lines)
        // El agente corta la conexión entera con un comando de más de 64 KiB (kMaxCommand de server.cpp).
        require(1 + p.size() <= MAX_COMMAND_BYTES) {
            "HOOKS_ADD de ${1 + p.size()} bytes: el agente acepta comandos de hasta $MAX_COMMAND_BYTES"
        }
        return frame(0x85, p.toByteArray())
    }

    // Comandos de memoria (v3, 0x86-0x8B): todos con `u32 reqId != 0` primero. Solo si AGENT_CAPS lo anunció.

    fun heapHisto(reqId: Int, top: Int): ByteArray {
        require(top in 0..0xFFFF) { "top fuera de rango: $top" }
        return mem(0x86, reqId, le(2) { putShort(top.toShort()) })
    }

    /** MODULES (0x99): lista los módulos nativos cargados. */
    fun modules(reqId: Int) = mem(0x99, reqId, ByteArray(0))

    /** NATIVE_READ (0x9A): [len] bytes (1..65536) desde la dirección absoluta [addr]. */
    fun nativeRead(reqId: Int, addr: Long, len: Int): ByteArray {
        require(len in 1..65536) { "largo fuera de rango: $len" }
        return mem(0x9A, reqId, le(12) { putLong(addr); putInt(len) })
    }

    /** NATIVE_FIND (0x9B): busca [pattern] (1..256 bytes) en las regiones legibles; [module] null = todo el proceso; [max] 1..200; [from]/[to] acotan el escaneo a [from,to) y [after] reanuda (usa el scannedTo previo). */
    fun nativeFind(reqId: Int, pattern: ByteArray, module: String?, max: Int, from: Long = 0, to: Long = 0, after: Long = 0): ByteArray {
        require(pattern.size in 1..256) { "patrón de ${pattern.size} bytes: debe tener 1 a 256" }
        require(max in 1..200) { "max fuera de rango: $max" }
        return mem(0x9B, reqId, le(2) { putShort(max.toShort()) } + str(module ?: "") + le(2) { putShort(pattern.size.toShort()) } + pattern +
            // cola opcional (agente viejo = sin ella): u64 from, to, after; 0 = sin límite / sin cursor
            if (from == 0L && to == 0L && after == 0L) ByteArray(0) else le(24) { putLong(from); putLong(to); putLong(after) })
    }

    /** DEX_SCAN (0xA5): busca dex en memoria; [max] 1..64; [all] incluye lo file-backed del sistema/apk; [from]/[to] acotan el rango (to 0 = sin límite). */
    fun dexScan(reqId: Int, max: Int, all: Boolean, from: Long, to: Long): ByteArray {
        require(max in 1..64) { "max fuera de rango: $max" }
        return mem(0xA5, reqId, le(2) { putShort(max.toShort()) } + byteArrayOf(if (all) 1 else 0) + le(16) { putLong(from); putLong(to) })
    }

    /** CLASS_DUMP (0xA6): bytes de UNA clase viva por firma JNI [classSig] (`Lcom/foo/Bar;`); responde REPLY_STATUS con count = total y message = handle del byte[] fijado. */
    fun classDump(reqId: Int, classSig: String, listing: Boolean = false): ByteArray {
        require(classSig.isNotEmpty()) { "classSig vacío" }
        return mem(0xA6, reqId, str(classSig) + byteArrayOf(if (listing) 1 else 0)) // byte final: formato (0 dex, 1 listing)
    }

    /** CLASSES (0xA4): enumera clases por interfaz ([mode] 0, [query] = nombre con puntos) por retorno JNI ([mode] 1, [query] p. ej. "[B") o por clase/interfaz asignable ([mode] 2, nombre con puntos) o por método declarado ([mode] 3, nombre exacto); [inApp] limita al classloader de la app; [from] índice de paginación; [limit] 1..500. */
    fun classes(reqId: Int, mode: Int, query: String, inApp: Boolean, from: Int, limit: Int): ByteArray {
        require(mode in 0..6) { "mode fuera de rango: $mode" }
        require(from >= 0) { "from negativo: $from" }
        require(limit in 1..500) { "limit fuera de rango: $limit" }
        return mem(0xA4, reqId, byteArrayOf(mode.toByte(), if (inApp) 1 else 0) + le(4) { putInt(from) } + le(2) { putShort(limit.toShort()) } + str(query))
    }

    /** NATIVE_HOOK_SET (0x9C): engancha una función de [module] por [loc] (patrón hex, `0xADDR` o `+0xOFF`), volcando [dump]. */
    fun nativeHookSet(reqId: Int, module: String, loc: String, maxHits: Int, dump: String, hw: Boolean = false, all: Boolean = false): ByteArray {
        require(maxHits in 1..65535) { "maxHits fuera de rango: $maxHits" }
        // u8 finales opcionales y posicionales: hw (1 = breakpoint de hardware), luego all (1 = todos los módulos que casen).
        // Para mandar all hay que mandar también hw delante; sin ninguno, frame sin esos bytes (compatible con el agente viejo).
        val tail = if (all) byteArrayOf(if (hw) 1 else 0, 1) else if (hw) byteArrayOf(1) else ByteArray(0)
        return mem(0x9C, reqId, str(module) + str(loc) + le(2) { putShort(maxHits.toShort()) } + str(dump) + tail)
    }

    /** NATIVE_HOOK_CLEAR (0x9D): quita el gancho nativo [id] (0..7), o todos con [id] = 0xFFFF. */
    fun nativeHookClear(reqId: Int, id: Int) = mem(0x9D, reqId, le(2) { putShort(u16(id, "id")) })

    /** NATIVE_HOOK_LIST (0x9E): lista los ganchos nativos instalados. */
    fun nativeHookList(reqId: Int) = mem(0x9E, reqId, ByteArray(0))

    /** STATE_WATCH (0x9F): vigila el campo [field] (firma [sig], vacía = cualquiera) de [classSig]; [initial] pide el valor actual; [full] sin recorte de 4096. */
    fun stateWatch(reqId: Int, classSig: String, field: String, sig: String, initial: Boolean, full: Boolean = false) =
        mem(0x9F, reqId, byteArrayOf(0) + str(classSig) + str(field) + str(sig) + byteArrayOf(((if (initial) 1 else 0) or (if (full) 2 else 0)).toByte()))

    /** STATE_WATCH nativo (0x9F, tipo 1 = hw, 2 = poll): [value] = offset en [module] o, con módulo vacío, dirección absoluta. */
    fun stateWatchNative(reqId: Int, module: String, value: Long, len: Int, hw: Boolean, periodMs: Int): ByteArray {
        require(len > 0 && periodMs >= 0) { "len/periodMs fuera de rango" }
        return mem(0x9F, reqId, byteArrayOf(if (hw) 1 else 2) + str(module) + le(16) { putLong(value); putInt(len); putInt(periodMs) })
    }

    /** STATE_FRAMEWORKS (0xA1): enciende/apaga la categoría de contenedores estándar (apagada por defecto en el agente). */
    fun stateFrameworks(reqId: Int, on: Boolean) = mem(0xA1, reqId, byteArrayOf(if (on) 1 else 0))

    /** STATE_UNWATCH (0xA0): quita la vigilancia [watchId]. */
    fun stateUnwatch(reqId: Int, watchId: Int) = mem(0xA0, reqId, le(2) { putShort(u16(watchId, "watchId")) })


    fun heapFind(reqId: Int, classSig: String, max: Int, subclasses: Boolean, hash: Int?) =
        find(reqId, classSig, max, (if (subclasses) 1 else 0) or (if (hash != null) 2 else 0), hash ?: 0)

    /** HEAP_FIND bandera 8: las clases cargadas cuyo nombre coincide con [classSig] (vista de estáticos). */
    fun heapFindClasses(reqId: Int, classSig: String) = find(reqId, classSig, 0, 8, 0)

    /** HEAP_FIND bandera 4: texto en todo el heap; [after] reanuda un recorrido recortado. [where]: 1 String, 2 char[], 4 byte[]; [mode]: 1 sin mayúsculas, 2 bytes crudos. */
    fun heapFindText(reqId: Int, pattern: ByteArray, where: Int, mode: Int, max: Int, after: Int = 0): ByteArray {
        require(after >= 0) { "after negativo: $after" }
        require(where in 1..7) { "dónde inválido: $where" }
        require(mode in 0..3) { "modo inválido: $mode" }
        require(pattern.size in 1..256) { "patrón de ${pattern.size} bytes: debe tener 1 a 256" }
        val tail = le(6) { put(where.toByte()); put(mode.toByte()); putInt(pattern.size) } + pattern
        return find(reqId, "", max, 4, after, tail)  // after = objetos ya recorridos (scannedTo): viaja en el campo hash
    }

    /** [index] null = el objeto mismo (0xFFFFFFFF). [handle] de objeto, o de clase (bit 62) para los estáticos. */
    fun objOpen(reqId: Int, handle: Long, index: Int?, from: Int = 0) =
        mem(0x88, reqId, le(16) { putLong(handle); putInt(index ?: -1); putInt(from) })

    /** PIN (0xA2): [mode] 1 fija el [handle] (el GC no lo recolecta), 2 lo suelta, 3 suelta todos ([handle] se ignora). */
    fun pin(reqId: Int, mode: Int, handle: Long): ByteArray {
        require(mode in 1..3) { "modo de pin inválido: $mode" }
        return mem(0xA2, reqId, le(9) { put(mode.toByte()); putLong(handle) })
    }

    /** HANDLE_READ (0xA3; 0xA2 lo tomó PIN de Task G): trozo [offset, offset+len) de un String/byte[]/char[]/arreglo primitivo; len 1..16384. */
    fun handleRead(reqId: Int, handle: Long, offset: Long, len: Int): ByteArray {
        require(offset in 0..0xFFFFFFFFL) { "offset fuera de rango: $offset" }
        require(len in 1..16384) { "largo fuera de rango: $len" }
        return mem(0xA3, reqId, le(16) { putLong(handle); putInt(offset.toInt()); putInt(len) })
    }

    fun objReferrers(reqId: Int, handle: Long, max: Int): ByteArray {
        require(max in 0..0xFFFF) { "max fuera de rango: $max" }
        return mem(0x89, reqId, le(10) { putLong(handle); putShort(max.toShort()) })
    }
    fun allocStart(reqId: Int, sampleEvery: Int, maxMs: Int): ByteArray {
        require(sampleEvery >= 1) { "cadaN debe ser >= 1: $sampleEvery" }
        require(maxMs >= 0) { "maxMs negativo: $maxMs" }
        return mem(0x8A, reqId, le(8) { putInt(sampleEvery); putInt(maxMs) })
    }
    fun allocStop(reqId: Int) = mem(0x8B, reqId, ByteArray(0))

    private fun find(reqId: Int, sig: String, max: Int, flags: Int, hash: Int, tail: ByteArray = ByteArray(0)): ByteArray {
        require(max >= 0) { "max negativo: $max" }
        val s = sig.toByteArray(Charsets.UTF_8)
        require(s.size <= 4096) { "classSig de ${s.size} bytes: el agente acepta hasta 4096" } // kMaxSig de memwire.cpp
        val head = le(4) { putInt(s.size) } + s + le(9) { putInt(max); put(flags.toByte()); putInt(hash) }
        require(1 + 4 + head.size + tail.size <= MAX_COMMAND_BYTES) { "HEAP_FIND de más de $MAX_COMMAND_BYTES bytes" }
        return mem(0x87, reqId, head + tail)
    }

    private fun mem(type: Int, reqId: Int, body: ByteArray): ByteArray {
        require(reqId != 0) { "reqId 0 está reservado" }
        return frame(type, le(4) { putInt(reqId) } + body)
    }

    /** Tope de `len` (tipo + payload) de un comando en el agente. */
    const val MAX_COMMAND_BYTES = 64 * 1024

    /** Tope de `len` de IV_NET_RULE_SET (0x93): cuerpo de hasta 4 MiB + 64 KiB (kMaxNetBody + kMaxIvCommand del agente). */
    const val MAX_NET_RULE_COMMAND_BYTES = 4 * 1024 * 1024 + 64 * 1024
    private const val MAX_NET_BODY = 4 * 1024 * 1024
    private const val MAX_NET_PATTERN = 512
    private const val MAX_HTTP_METHOD = 16

    // Comandos de intervención (fase 7, 0x8C-0x95): todos con `u32 reqId != 0` primero. Solo con `allow intervene` y AGENT_CAPS INTERVENE.

    /**
     * [flags]: bit 1 una vez, bit 2 solo hilo principal. [line] -1 = entrada del método. [timeoutMs] 0 = por defecto.
     * [action] (G3): sufijo `u8 hasAction` y, si hay, `u8 tipo` (0 set-local, 1 force-return) + params. Sin acción, `u8 0`.
     */
    fun ivBpSet(reqId: Int, bpId: Int, classSig: String, method: String, sig: String, line: Int, flags: Int, timeoutMs: Int, cond: String, action: com.lordmacu.inspector.intervene.BpAction? = null): ByteArray {
        require(flags in 0..3) { "flags fuera de rango: $flags" }
        val suffix = when (action) {
            null -> byteArrayOf(0)
            is com.lordmacu.inspector.intervene.BpAction.SetLocal ->
                byteArrayOf(1, 0) + le(4) { putShort(u16(action.depth, "depth")); putShort(u16(action.slot, "slot")) } + value(action.value)
            is com.lordmacu.inspector.intervene.BpAction.ForceReturn -> byteArrayOf(1, 1) + value(action.value)
        }
        return iv(0x8C, reqId, le(2) { putShort(u16(bpId, "bpId")) } + str(classSig) + str(method) + str(sig) +
            le(9) { putInt(line); put(flags.toByte()); putInt(timeoutMs) } + str(cond) + suffix)
    }
    fun ivBpClear(reqId: Int, bpId: Int) = iv(0x8D, reqId, le(2) { putShort(u16(bpId, "bpId")) })

    /** [parkId] -1 = todos los hilos detenidos (0xFFFFFFFF). [mode]: 0 continuar, 1 paso dentro, 2 paso por encima, 3 salir del método. */
    fun ivResume(reqId: Int, parkId: Int, mode: Int): ByteArray {
        require(mode in 0..4) { "modo fuera de rango: $mode" }
        return iv(0x8E, reqId, le(5) { putInt(parkId); put(mode.toByte()) })
    }
    fun ivInspect(reqId: Int, parkId: Int, depth: Int) = iv(0x8F, reqId, le(6) { putInt(parkId); putShort(u16(depth, "depth")) })
    fun ivSetLocal(reqId: Int, parkId: Int, depth: Int, slot: Int, v: InputValue) =
        iv(0x90, reqId, le(8) { putInt(parkId); putShort(u16(depth, "depth")); putShort(u16(slot, "slot")) } + value(v))

    /** [action] 0 devolver [v] sin ejecutar, 1 reemplazar el argumento [argIndex]; [flags] 1 = una vez. */
    fun ivRuleSet(reqId: Int, ruleId: Int, classSig: String, method: String, sig: String, action: Int, argIndex: Int, v: InputValue, cond: String, flags: Int): ByteArray {
        require(action in 0..1) { "acción fuera de rango: $action" }
        require(argIndex in 0..255) { "argIndex fuera de rango: $argIndex" }
        require(flags in 0..1) { "flags fuera de rango: $flags" }
        return iv(0x91, reqId, le(2) { putShort(u16(ruleId, "ruleId")) } + str(classSig) + str(method) + str(sig) +
            byteArrayOf(action.toByte(), argIndex.toByte()) + value(v) + str(cond) + byteArrayOf(flags.toByte()))
    }
    fun ivRuleClear(reqId: Int, ruleId: Int) = iv(0x92, reqId, le(2) { putShort(u16(ruleId, "ruleId")) })

    fun ivNetRuleSet(reqId: Int, ruleId: Int, httpMethod: String, pattern: String, flags: Int, response: ByteArray): ByteArray {
        require(flags in 0..1) { "flags fuera de rango: $flags" }
        require(httpMethod.toByteArray(Charsets.UTF_8).size <= MAX_HTTP_METHOD) { "método HTTP de más de $MAX_HTTP_METHOD bytes" }
        require(pattern.toByteArray(Charsets.UTF_8).size <= MAX_NET_PATTERN) { "patrón de más de $MAX_NET_PATTERN bytes" }
        require(response.size <= MAX_NET_BODY) { "respuesta de ${response.size} bytes: el agente acepta hasta $MAX_NET_BODY" }
        return iv(0x93, reqId, le(2) { putShort(u16(ruleId, "ruleId")) } + str(httpMethod) + str(pattern) +
            byteArrayOf(flags.toByte()) + le(4) { putInt(response.size) } + response, MAX_NET_RULE_COMMAND_BYTES)
    }
    fun ivNetRuleClear(reqId: Int, ruleId: Int) = iv(0x94, reqId, le(2) { putShort(u16(ruleId, "ruleId")) })
    fun ivClearAll(reqId: Int) = iv(0x95, reqId, ByteArray(0))

    /** FORCE_RETURN (G2): fuerza el retorno del marco 0 del hilo detenido [parkId] con [v] (mismo formato que set-local/regla). */
    fun ivForceReturn(reqId: Int, parkId: Int, v: InputValue) = iv(0x96, reqId, le(4) { putInt(parkId) } + value(v))

    // Comandos de la API (fase 9, 0x97-0x98): `u32 reqId != 0` primero. 0x96 = CMD_IV_FORCE_RETURN (fase 7); el GET quedó sin uso.

    /** Tope de argumentos y de `timeoutMs` de CALL en el agente (kMaxApiArgs, kMaxCallTimeoutMs de apiwire.h). */
    const val MAX_CALL_ARGS = 32
    const val MAX_CALL_TIMEOUT_MS = 60000
    private const val MAX_API_NAME = 4096

    /** CALL: [timeoutMs] se recorta a 0..60000 (0 = el del agente). [handle] = receptor (0 si [static]). */
    fun call(
        reqId: Int, onMain: Boolean, static: Boolean, classSig: String, method: String, sig: String, handle: Long, timeoutMs: Int,
        args: List<InputValue>, newInst: Boolean = false, pin: Boolean = false, observe: Boolean = false, construct: Boolean = false,
    ): ByteArray {
        require(args.size <= MAX_CALL_ARGS) { "demasiados argumentos: ${args.size}" }
        val flags = (if (onMain) 1 else 0) or (if (static) 2 else 0) or (if (newInst) 4 else 0) or (if (pin) 8 else 0) or (if (observe) 16 else 0) or (if (construct) 32 else 0)
        val vals = ByteArrayOutputStream().also { o -> args.forEach { InputValueCodec.encode(it, o) } }.toByteArray()
        return api(0x97, reqId, byteArrayOf(flags.toByte()) + apiStr(classSig) + apiStr(method) + apiStr(sig) +
            le(12) { putLong(handle); putInt(timeoutMs.coerceIn(0, MAX_CALL_TIMEOUT_MS)) } + byteArrayOf(args.size.toByte()) + vals)
    }

    /** CLASS_METHODS: los métodos de [classSig]; con [inherited] también los de sus superclases. */
    fun classMethods(reqId: Int, classSig: String, inherited: Boolean) =
        api(0x98, reqId, apiStr(classSig) + byteArrayOf(if (inherited) 1 else 0))

    private fun apiStr(s: String): ByteArray {
        val n = s.toByteArray(Charsets.UTF_8).size
        require(n <= MAX_API_NAME) { "cadena de $n bytes: el agente acepta hasta $MAX_API_NAME" }
        return str(s)
    }

    private fun api(type: Int, reqId: Int, body: ByteArray): ByteArray {
        require(reqId != 0) { "reqId 0 está reservado" }
        val max = if (type == 0x98) 4 + 4 + MAX_API_NAME + 1 else MAX_COMMAND_BYTES
        require(4 + body.size <= max) { "comando 0x%02X con payload de ${4 + body.size} bytes: el agente acepta payloads de hasta $max".format(type) }
        return frame(type, le(4) { putInt(reqId) } + body)
    }

    private fun u16(v: Int, what: String): Short { require(v in 0..0xFFFF) { "$what fuera de rango: $v" }; return v.toShort() }
    private fun str(s: String) = s.toByteArray(Charsets.UTF_8).let { le(4) { putInt(it.size) } + it }
    private fun value(v: InputValue) = ByteArrayOutputStream().also { InputValueCodec.encode(v, it) }.toByteArray()

    private fun iv(type: Int, reqId: Int, body: ByteArray, max: Int = MAX_COMMAND_BYTES): ByteArray {
        require(reqId != 0) { "reqId 0 está reservado" }
        require(1 + 4 + body.size <= max) { "comando 0x%02X de ${1 + 4 + body.size} bytes: el agente acepta hasta $max".format(type) }
        return frame(type, le(4) { putInt(reqId) } + body)
    }

    private fun ByteArrayOutputStream.strList(list: List<String>) {
        write(le(2) { putShort(list.size.toShort()) })
        for (s in list) {
            val b = s.toByteArray(Charsets.UTF_8)
            write(le(4) { putInt(b.size) }); write(b)
        }
    }

    /** CMD_LIMITS v1 (4 bytes): lo entiende cualquier agente; `maxBytes` queda como estaba. */
    fun limits(maxStringBytes: Int) = frame(0x84, le(4) { putInt(maxStringBytes) })

    /**
     * CMD_LIMITS v2: `u32 maxStringBytes, u32 maxBytes` (el agente acota ambos a 64 KiB). Solo a agentes que anunciaron
     * `HELLO.version >= 2`: un agente v1 corta la conexión con este payload.
     */
    fun limits(maxStringBytes: Int, maxBytes: Int) =
        frame(0x84, le(8) { putInt(maxStringBytes); putInt(maxBytes) })

    /** Igual que [limits] de 4 bytes (alias que usa InspectorCtl con agentes v1). */
    fun limitsV1(maxStringBytes: Int) = limits(maxStringBytes)

    /** Tope de BYTES por defecto del agente (64 KiB, ver https://lordmacu.github.io/app-inspector/guias/protocolo/). */
    const val DEFAULT_MAX_BYTES = 64 * 1024

    private fun le(n: Int, f: ByteBuffer.() -> Unit) =
        ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).also(f).array()

    private fun frame(type: Int, payload: ByteArray = ByteArray(0)) =
        le(4) { putInt(1 + payload.size) } + byteArrayOf(type.toByte()) + payload
}
