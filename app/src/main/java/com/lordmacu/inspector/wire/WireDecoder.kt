package com.lordmacu.inspector.wire

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

open class ProtocolException(msg: String) : Exception(msg)

object WireDecoder {
    private const val MAX_BOXED_DEPTH = 8

    /** [typeAndPayload] = trama sin el u32 len inicial. */
    fun decode(typeAndPayload: ByteArray): AgentMessage {
        val b = ByteBuffer.wrap(typeAndPayload).order(ByteOrder.LITTLE_ENDIAN)
        try {
            return when (val type = b.get().toInt() and 0xFF) {
                0x01 -> AgentMessage.Hello(u16(b), b.int, str(b), b.get().toInt() != 0)
                0x02 -> AgentMessage.MethodDef(b.long, str(b), str(b), str(b))
                0x03 -> {
                    val ts = b.long; val tid = b.int; val depth = u16(b); val key = b.long
                    val argc = b.get().toInt() and 0xFF
                    AgentMessage.Enter(ts, tid, depth, key, List(argc) { value(b) })
                }
                0x04 -> {
                    val ts = b.long; val tid = b.int; val depth = u16(b); val key = b.long
                    val threw = (b.get().toInt() and 1) != 0
                    AgentMessage.Exit(ts, tid, depth, key, threw, value(b))
                }
                0x05 -> {
                    val total = b.long
                    // v1: solo el total (8 bytes); v2: total, traza, ganchos.
                    if (!b.hasRemaining()) AgentMessage.Dropped(total) else AgentMessage.Dropped(total, b.long, b.long)
                }
                0x06 -> AgentMessage.ThreadName(b.int, str(b))
                0x07 -> AgentMessage.HookDef(u16(b), str(b), str(b))
                0x08 -> {
                    val ts = b.long; val tid = b.int; val hookId = u16(b); val phase = b.get().toInt() and 0xFF
                    val objId = b.long
                    val n = b.get().toInt() and 0xFF
                    AgentMessage.Hook(ts, tid, hookId, phase, objId, List(n) { value(b) })
                }
                0x09 -> {
                    val reqId = b.int; val status = b.get().toInt() and 0xFF
                    val n = u16(b)
                    AgentMessage.HooksResult(reqId, status, List(n) { HookAddResult(u16(b), b.get().toInt() and 0xFF) })
                }
                0x0B -> AgentMessage.AgentCaps(b.int)
                0x0C -> AgentMessage.ReplyStatus(b.int, u8(b), u32(b), b.long, str(b))
                0x0D -> {
                    val reqId = b.int; val pause = b.long; val objs = b.long; val bytes = b.long
                    AgentMessage.HeapHistoResult(reqId, pause, objs, bytes, List(u16(b)) { HistoRow(str(b), b.long, b.long) })
                }
                0x0E -> {
                    val reqId = b.int; val handle = b.long; val sig = str(b); val hash = b.int; val size = b.long
                    val al = b.int; val from = b.int
                    val fields = List(u16(b)) { HeapField(str(b), str(b), value(b)) }
                    AgentMessage.HeapObject(
                        reqId, handle, sig, hash, size, if (al == -1 || al == -2) null else al, from, fields, statics = al == -2,
                    )
                }
                0x0F -> {
                    val reqId = b.int; val status = u8(b)
                    AgentMessage.HeapRefs(reqId, status, List(u16(b)) { HeapRef(u8(b), b.long, str(b), b.int, str(b)) })
                }
                0x10 -> {
                    val reqId = b.int; val status = u8(b); val dur = b.long; val every = b.int
                    val total = b.long; val tbytes = b.long; val sampled = b.long; val lost = b.long
                    val classes = List(u16(b)) { HistoRow(str(b), b.long, b.long) }
                    val sites = List(u16(b)) {
                        AllocSite(str(b), b.long, b.long, List(u8(b)) { AllocFrame(str(b), str(b), b.int) })
                    }
                    AgentMessage.AllocStats(reqId, status, dur, every, total, tbytes, sampled, lost, classes, sites)
                }
                // Mensaje nuevo de un agente más reciente: se conserva crudo para que el grabador lo salte y lo cuente.
                else -> AgentMessage.Unknown(type, typeAndPayload.copyOfRange(1, typeAndPayload.size))
            }
        } catch (e: BufferUnderflowException) {
            throw ProtocolException("trama corta")
        }
    }

    private fun u8(b: ByteBuffer) = b.get().toInt() and 0xFF
    private fun u32(b: ByteBuffer) = b.int.toLong() and 0xFFFFFFFFL
    private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF

    internal fun str(b: ByteBuffer): String {
        val n = b.int
        if (n < 0 || n > b.remaining()) throw ProtocolException("longitud de cadena inválida: $n")
        return String(ByteArray(n).also { b.get(it) }, Charsets.UTF_8)
    }

    internal fun value(b: ByteBuffer, depth: Int = 0): WireValue = when (val tag = b.get().toInt() and 0xFF) {
        0 -> WireValue.Void
        1 -> WireValue.Null
        2 -> WireValue.IntV(b.int)
        3 -> WireValue.LongV(b.long)
        4 -> WireValue.FloatV(b.float)
        5 -> WireValue.DoubleV(b.double)
        6 -> WireValue.BoolV(b.get().toInt() != 0)
        7 -> WireValue.CharV(u16(b).toChar())
        8 -> { val t = b.get().toInt() != 0; WireValue.Str(str(b), t) }
        9 -> WireValue.Obj(str(b), b.int)
        10 -> WireValue.Arr(str(b), b.int, b.int)
        11 -> {
            if (depth >= MAX_BOXED_DEPTH) throw ProtocolException("BOXED demasiado anidado")
            WireValue.Boxed(str(b), value(b, depth + 1))
        }
        12 -> WireValue.Unreadable
        13 -> {
            val t = b.get().toInt() != 0
            val total = b.int.toLong() and 0xFFFFFFFFL
            val n = b.int
            if (n < 0 || n > b.remaining() || n > total) throw ProtocolException("longitud de bytes inválida: $n de $total")
            WireValue.Bytes(ByteArray(n).also { b.get(it) }, t, total)
        }
        else -> throw ProtocolException("tag de valor desconocido $tag")
    }
}
