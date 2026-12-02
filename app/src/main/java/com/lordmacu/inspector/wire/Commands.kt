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
     * HOOKS_ADD (v3): `u32 reqId, u16 n, str × n` (líneas de la gramática de ganchos, docs/protocol.md). El agente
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

    fun heapFind(reqId: Int, classSig: String, max: Int, subclasses: Boolean, hash: Int?) =
        find(reqId, classSig, max, (if (subclasses) 1 else 0) or (if (hash != null) 2 else 0), hash ?: 0)

    /** HEAP_FIND bandera 8: las clases cargadas cuyo nombre coincide con [classSig] (vista de estáticos). */
    fun heapFindClasses(reqId: Int, classSig: String) = find(reqId, classSig, 0, 8, 0)

    /** HEAP_FIND bandera 4: texto en todo el heap. [where]: 1 String, 2 char[], 4 byte[]; [mode]: 1 sin mayúsculas, 2 bytes crudos. */
    fun heapFindText(reqId: Int, pattern: ByteArray, where: Int, mode: Int, max: Int): ByteArray {
        require(where in 1..7) { "dónde inválido: $where" }
        require(mode in 0..3) { "modo inválido: $mode" }
        require(pattern.size in 1..256) { "patrón de ${pattern.size} bytes: debe tener 1 a 256" }
        val tail = le(6) { put(where.toByte()); put(mode.toByte()); putInt(pattern.size) } + pattern
        return find(reqId, "", max, 4, 0, tail)
    }

    /** [index] null = el objeto mismo (0xFFFFFFFF). [handle] de objeto, o de clase (bit 62) para los estáticos. */
    fun objOpen(reqId: Int, handle: Long, index: Int?, from: Int = 0) =
        mem(0x88, reqId, le(16) { putLong(handle); putInt(index ?: -1); putInt(from) })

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

    /** Tope de BYTES por defecto del agente (64 KiB, ver docs/protocol.md). */
    const val DEFAULT_MAX_BYTES = 64 * 1024

    private fun le(n: Int, f: ByteBuffer.() -> Unit) =
        ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).also(f).array()

    private fun frame(type: Int, payload: ByteArray = ByteArray(0)) =
        le(4) { putInt(1 + payload.size) } + byteArrayOf(type.toByte()) + payload
}
