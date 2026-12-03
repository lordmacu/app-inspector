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

    /** Dirección absoluta a leer: [spec] = `0xADDR` o `módulo+0xOFF` (el módulo se busca por nombre de archivo). */
    fun resolve(spec: String, modules: () -> List<NativeModule>): Long {
        val mo = parseModuleOffset(spec)
        if (mo == null) return spec.removePrefix("0x").toULongOrNull(16)?.toLong() ?: throw IllegalArgumentException("dirección inválida: $spec")
        val m = modules().filter { it.name == mo.first }.minByOrNull { it.base }
            ?: throw IllegalArgumentException("módulo no cargado: ${mo.first} (usa modules para ver la lista)")
        return m.base + mo.second
    }

    /** Módulo que contiene [addr] y el offset dentro de él, o null. */
    fun locate(addr: Long, modules: List<NativeModule>): Pair<NativeModule, Long>? =
        modules.firstOrNull { addr.toULong() >= it.base.toULong() && addr.toULong() - it.base.toULong() < it.size.toULong() }
            ?.let { it to addr - it.base }

    fun hex(a: Long) = "0x" + java.lang.Long.toHexString(a)

    fun hexDump(d: ByteArray) = d.joinToString(" ") { "%02x".format(Locale.ROOT, it) }
    fun ascii(d: ByteArray) = String(CharArray(d.size) { val c = d[it].toInt() and 0xFF; if (c in 0x20..0x7e) c.toChar() else '.' })

    fun modulesJson(sessionId: Long, mods: List<NativeModule>) =
        "{\"sessionId\":$sessionId,\"modules\":" + mods.joinToString(",", "[", "]") {
            "{\"name\":${Json.quote(it.name)},\"base\":\"${hex(it.base)}\",\"size\":${it.size},\"path\":${Json.quote(it.path)}}"
        } + "}"

    fun readJson(sessionId: Long, addr: Long, data: ByteArray, at: Pair<NativeModule, Long>?) =
        "{\"sessionId\":$sessionId,\"address\":\"${hex(addr)}\",\"length\":${data.size}," +
            "\"module\":${at?.let { Json.quote(it.first.name + "+" + hex(it.second)) } ?: "null"}," +
            "\"hex\":\"${hexDump(data)}\",\"ascii\":${Json.quote(ascii(data))}}"

    /** Resultado de `native-hook set`: la ranura, la dirección y dónde quedó; los disparos salen por `events --category nhook`. */
    fun hookSetJson(sessionId: Long, id: Int, address: String, where: String) =
        "{\"sessionId\":$sessionId,\"id\":$id,\"address\":${Json.quote(address)},\"where\":${Json.quote(where)},\"category\":\"nhook\"}"

    fun hookListJson(sessionId: Long, hooks: List<com.lordmacu.inspector.wire.NativeHook>) =
        "{\"sessionId\":$sessionId,\"hooks\":" + hooks.joinToString(",", "[", "]") {
            "{\"id\":${it.id},\"address\":\"${hex(it.addr)}\",\"where\":${Json.quote(it.desc)},\"dump\":${Json.quote(it.dump)},\"hits\":${it.hits}}"
        } + "}"

    fun hookClearJson(sessionId: Long, cleared: Int) = "{\"sessionId\":$sessionId,\"cleared\":$cleared}"
}
