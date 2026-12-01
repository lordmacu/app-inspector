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
