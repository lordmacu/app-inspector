package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.ProtocolException
import com.lordmacu.inspector.wire.WireDecoder
import com.lordmacu.inspector.wire.WireValue
import java.io.ByteArrayOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Codifica/decodifica `value` con el layout exacto del protocolo (little-endian). */
object ValueCodec {
    fun encode(v: WireValue): ByteArray = ByteArrayOutputStream().also { write(it, v) }.toByteArray()

    fun decode(bytes: ByteArray): WireValue = value(buf(bytes))

    /** `u8 count` + valores. */
    fun encodeList(list: List<WireValue>): ByteArray {
        // El conteo va en un u8 del protocolo: más de 255 valores se descartan (el agente nunca manda tantos).
        val items = list.take(255)
        val o = ByteArrayOutputStream()
        o.write(items.size)
        items.forEach { write(o, it) }
        return o.toByteArray()
    }

    fun decodeList(bytes: ByteArray): List<WireValue> {
        val b = buf(bytes)
        return try {
            val n = b.get().toInt() and 0xFF
            List(n) { value(b) }
        } catch (e: BufferUnderflowException) {
            throw ProtocolException("valor corto")
        }
    }

    private fun buf(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteArrayOutputStream.u32(x: Int) = write(le(4).putInt(x).array())

    private fun ByteArrayOutputStream.str(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        u32(bytes.size)
        write(bytes)
    }

    private fun write(o: ByteArrayOutputStream, v: WireValue) {
        when (v) {
            WireValue.Void -> o.write(0)
            WireValue.Null -> o.write(1)
            is WireValue.IntV -> { o.write(2); o.u32(v.v) }
            is WireValue.LongV -> { o.write(3); o.write(le(8).putLong(v.v).array()) }
            is WireValue.FloatV -> { o.write(4); o.write(le(4).putFloat(v.v).array()) }
            is WireValue.DoubleV -> { o.write(5); o.write(le(8).putDouble(v.v).array()) }
            is WireValue.BoolV -> { o.write(6); o.write(if (v.v) 1 else 0) }
            is WireValue.CharV -> { o.write(7); o.write(le(2).putShort(v.v.code.toShort()).array()) }
            is WireValue.Str -> { o.write(8); o.write(if (v.truncated) 1 else 0); o.str(v.text) }
            is WireValue.Obj -> { o.write(9); o.str(v.classSig); o.u32(v.hash) }
            is WireValue.Arr -> { o.write(10); o.str(v.classSig); o.u32(v.length); o.u32(v.hash) }
            is WireValue.Boxed -> { o.write(11); o.str(v.classSig); write(o, v.value) }
            WireValue.Unreadable -> o.write(12)
            is WireValue.Bytes -> { o.write(13); o.write(if (v.truncated) 1 else 0); o.u32(v.totalLen.toInt()); o.u32(v.data.size); o.write(v.data) }
        }
    }

    private fun value(b: ByteBuffer): WireValue = try {
        WireDecoder.value(b)
    } catch (e: BufferUnderflowException) {
        throw ProtocolException("valor corto")
    }
}
