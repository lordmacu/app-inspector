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
                0x0A -> {
                    val n = u16(b)
                    AgentMessage.NativeLibs(List(n) { NativeLib(b.get().toInt() and 0xFF, str(b), str(b)) })
                }
                0x0B -> AgentMessage.AgentCaps(b.int)
                0x0C -> {
                    val reqId = b.int; val status = u8(b); val count = u32(b); val pause = b.long; val msg = str(b)
                    AgentMessage.ReplyStatus(reqId, status, count, pause, msg, if (b.remaining() >= 4) u32(b) else 0)
                }
                0x0D -> {
                    val reqId = b.int; val pause = b.long; val objs = b.long; val bytes = b.long
                    AgentMessage.HeapHistoResult(reqId, pause, objs, bytes, list(b) { HistoRow(str(b), b.long, b.long) })
                }
                0x0E -> {
                    val reqId = b.int; val handle = b.long; val sig = str(b); val hash = b.int; val size = b.long
                    val al = b.int; val from = b.int
                    var fields = list(b) { HeapField(str(b), str(b), value(b)) }
                    // Cola opcional (agente nuevo): `u16 k, str x k, u16 indice x n` = clase que declara cada campo.
                    if (b.hasRemaining() && fields.isNotEmpty()) {
                        val owners = list(b) { str(b) }
                        fields = fields.map { it.copy(owner = owners.getOrNull(u16(b))) }
                    }
                    AgentMessage.HeapObject(
                        reqId, handle, sig, hash, size, if (al >= 0) al else if (al == -1 || al == -2) null else throw ProtocolException("largoArreglo inválido: $al"), from, fields, statics = al == -2,
                    )
                }
                0x0F -> {
                    val reqId = b.int; val status = u8(b)
                    AgentMessage.HeapRefs(reqId, status, list(b) { HeapRef(u8(b), b.long, str(b), b.int, str(b)) })
                }
                0x10 -> {
                    val reqId = b.int; val status = u8(b); val dur = b.long; val every = b.int
                    val total = b.long; val tbytes = b.long; val sampled = b.long; val lost = b.long
                    val classes = list(b) { HistoRow(str(b), b.long, b.long) }
                    val sites = list(b) {
                        AllocSite(str(b), b.long, b.long, buildList { repeat(u8(b)) { add(AllocFrame(str(b), str(b), b.int, b.int)) } })
                    }
                    AgentMessage.AllocStats(reqId, status, dur, every, total, tbytes, sampled, lost, classes, sites)
                }
                0x11 -> {
                    val parkId = b.int; val bpId = u16(b); val reason = u8(b); val ts = b.long; val tid = b.int
                    val timeout = b.int; val thisH = b.long
                    val frames = list(b) { IvFrameInfo(str(b), str(b), str(b), b.long, b.int) }
                    AgentMessage.IvParked(parkId, bpId, reason, ts, tid, timeout, thisH, frames, locals(b))
                }
                0x12 -> AgentMessage.IvResumed(b.int, u8(b), b.long)
                0x13 -> AgentMessage.IvFrame(b.int, b.int, u16(b), locals(b))
                0x14 -> AgentMessage.IvEvent(b.long, b.int, u8(b), u16(b), b.long, str(b))
                0x16 -> AgentMessage.CallResult(b.int, u8(b), b.long, b.long, value(b), str(b), str(b))
                0x17 -> AgentMessage.Methods(b.int, u8(b), list(b) { MethodInfo(str(b), str(b), str(b), b.int) })
                0x18 -> AgentMessage.Modules(b.int, list(b) { NativeModule(str(b), str(b), b.long, b.long) })
                0x19 -> AgentMessage.NativeBytes(b.int, b.long, ByteArray(b.int.also { if (it < 0 || it > b.remaining()) throw ProtocolException("largo inválido: $it") }).also { b.get(it) })
                0x1A -> AgentMessage.NativeHits(b.int, u8(b) != 0, b.long, list(b) {
                    NativeHit(b.long, u8(b), ByteArray(u8(b).also { if (it > b.remaining()) throw ProtocolException("largo inválido: $it") }).also { b.get(it) })
                }, if (b.remaining() >= 8) b.long else 0L)
                0x1B -> AgentMessage.NativeHookList(b.int, list(b) { NativeHook(u16(b), b.long, str(b), str(b), b.long) })
                0x1C -> AgentMessage.HandleBytes(b.int, u8(b), b.long, u32(b), ByteArray(b.int.also { if (it < 0 || it > b.remaining()) throw ProtocolException("largo inválido: $it") }).also { b.get(it) })
                0x1D -> {
                    val reqId = b.int; val trunc = u8(b) != 0; val total = u32(b).toInt(); val scanned = u32(b).toInt()
                    val cls = list(b) { ClassInfo(str(b), str(b), list(b) { str(b) }, list(b) { ClassMember(str(b), str(b)) }) }
                    // dos colas opcionales y excluyentes por modo: modo 3 = u32 nativeSkipped (exactamente 4 bytes); modo 4 = u16 nAnn + registros (2 bytes si 0, >=13 si hay). 4 bytes nunca es cola de modo 4, así que el tamaño las distingue sin saber el modo.
                    when {
                        b.remaining() == 4 -> AgentMessage.ClassList(reqId, trunc, total, scanned, cls, nativeSkipped = u32(b).toInt())
                        b.remaining() >= 2 -> AgentMessage.ClassList(reqId, trunc, total, scanned, cls, annotations = list(b) { ClassAnn(u16(b), u8(b), str(b), str(b)) })
                        else -> AgentMessage.ClassList(reqId, trunc, total, scanned, cls)
                    }
                }
                0x1E -> AgentMessage.DexHits(b.int, u8(b) != 0, b.long, b.long, list(b) { DexHit(b.long, u32(b), u8(b), u8(b), str(b)) })
                // Mensaje nuevo de un agente más reciente: se conserva crudo para que el grabador lo salte y lo cuente.
                else -> AgentMessage.Unknown(type, typeAndPayload.copyOfRange(1, typeAndPayload.size))
            }
        } catch (e: BufferUnderflowException) {
            throw ProtocolException("trama corta")
        }
    }

    /** `u16 n` seguido de n elementos; sin reservar n por adelantado (un cuerpo hostil anuncia 65535 y trae 0). */
    private inline fun <T> list(b: ByteBuffer, f: () -> T): List<T> = buildList { repeat(u16(b)) { add(f()) } }

    private fun locals(b: ByteBuffer) = list(b) { IvLocal(str(b), str(b), u16(b), b.long, value(b)) }

    private fun u8(b: ByteBuffer) = b.get().toInt() and 0xFF
    private fun u32(b: ByteBuffer) = b.int.toLong() and 0xFFFFFFFFL
    private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF

    internal fun str(b: ByteBuffer): String {
        val n = b.int
        if (n < 0) throw ProtocolException("longitud de cadena inválida: $n")
        if (n > b.remaining()) throw BufferUnderflowException() // corte, no corrupción (ver CopyCodec)
        return mutf8(ByteArray(n).also { b.get(it) })
    }

    /**
     * El agente manda cadenas con `GetStringUTFRegion` (UTF-8 modificado de JNI: NUL = C0 80, suplementarios como dos
     * sustitutos de 3 bytes); también se aceptan los 4 bytes del UTF-8 estándar. Lo inválido pasa a U+FFFD.
     */
    internal fun mutf8(a: ByteArray): String {
        if (a.all { it >= 0 }) return String(a, Charsets.ISO_8859_1) // solo ASCII
        val sb = StringBuilder(a.size)
        var i = 0
        fun cont(k: Int) = k < a.size && (a[k].toInt() and 0xC0) == 0x80
        while (i < a.size) {
            val c = a[i].toInt() and 0xFF
            when {
                c < 0x80 -> { sb.append(c.toChar()); i++ }
                (c in 0xC2..0xDF || c == 0xC0 && i + 1 < a.size && a[i + 1].toInt() and 0xFF == 0x80) && cont(i + 1) -> { sb.append((((c and 0x1F) shl 6) or (a[i + 1].toInt() and 0x3F)).toChar()); i += 2 }
                c in 0xE0..0xEF && cont(i + 1) && cont(i + 2) -> {
                    val u = ((c and 0x0F) shl 12) or ((a[i + 1].toInt() and 0x3F) shl 6) or (a[i + 2].toInt() and 0x3F)
                    sb.append(if (u < 0x800) '�' else u.toChar()) // forma larga (overlong) = inválida
                    i += 3
                }
                c in 0xF0..0xF4 && cont(i + 1) && cont(i + 2) && cont(i + 3) -> {
                    val cp = ((c and 0x07) shl 18) or ((a[i + 1].toInt() and 0x3F) shl 12) or ((a[i + 2].toInt() and 0x3F) shl 6) or (a[i + 3].toInt() and 0x3F)
                    if (cp in 0x10000..0x10FFFF) sb.appendCodePoint(cp) else sb.append('�'); i += 4
                }
                else -> { sb.append('�'); i++ }
            }
        }
        // Sustitutos sueltos (sin su par) son inválidos.
        for (k in 0 until sb.length) {
            val ch = sb[k]
            if (Character.isHighSurrogate(ch) && !(k + 1 < sb.length && Character.isLowSurrogate(sb[k + 1])) ||
                Character.isLowSurrogate(ch) && !(k > 0 && Character.isHighSurrogate(sb[k - 1]))) sb.setCharAt(k, '�')
        }
        return sb.toString()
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
            if (n < 0 || n > total) throw ProtocolException("longitud de bytes inválida: $n de $total")
            if (n > b.remaining()) throw BufferUnderflowException()
            WireValue.Bytes(ByteArray(n).also { b.get(it) }, t, total)
        }
        else -> throw ProtocolException("tag de valor desconocido $tag")
    }
}
