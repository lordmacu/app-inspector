package com.lordmacu.inspector.wire

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Commands {
    fun start() = frame(0x81)
    fun stop() = frame(0x82)

    fun filters(include: List<String>, exclude: List<String>): ByteArray {
        val p = ByteArrayOutputStream()
        for (list in listOf(include, exclude)) {
            p.write(le(2) { putShort(list.size.toShort()) })
            for (s in list) {
                val b = s.toByteArray(Charsets.UTF_8)
                p.write(le(4) { putInt(b.size) }); p.write(b)
            }
        }
        return frame(0x83, p.toByteArray())
    }

    /** Tope por defecto de un valor BYTES en el agente (64 KiB). */
    const val DEFAULT_MAX_BYTES = 64 * 1024

    /** CMD_LIMITS v2: `u32 maxStringBytes, u32 maxBytes` (el agente acota ambos a 64 KiB). */
    fun limits(maxStringBytes: Int, maxBytes: Int) =
        frame(0x84, le(8) { putInt(maxStringBytes); putInt(maxBytes) })

    /** CMD_LIMITS de la fase 1 (agente con HELLO.version 1): solo `u32 maxStringBytes`. */
    fun limitsV1(maxStringBytes: Int) = frame(0x84, le(4) { putInt(maxStringBytes) })

    private fun le(n: Int, f: ByteBuffer.() -> Unit) =
        ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).also(f).array()

    private fun frame(type: Int, payload: ByteArray = ByteArray(0)) =
        le(4) { putInt(1 + payload.size) } + byteArrayOf(type.toByte()) + payload
}
