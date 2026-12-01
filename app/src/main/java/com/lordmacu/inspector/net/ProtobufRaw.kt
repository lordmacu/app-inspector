package com.lordmacu.inspector.net

import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

sealed class ProtoValue {
    data class Varint(val v: Long) : ProtoValue()
    data class Fixed32(val v: Int) : ProtoValue()
    data class Fixed64(val v: Long) : ProtoValue()
    /** Delimitado por longitud: texto, mensaje anidado (heurística) o bytes. */
    class Bytes(val bytes: ByteArray, val text: String?, val nested: List<ProtoField>?) : ProtoValue()
}

data class ProtoField(val number: Int, val wireType: Int, val value: ProtoValue)

object ProtobufRaw {
    private const val MAX_DEPTH = 6
    /** Campos totales por decodificación (toda la recursión): acota la memoria con cuerpos de 8 MiB. */
    const val MAX_FIELDS = 10_000

    /**
     * Decodifica un mensaje protobuf sin esquema; null si los bytes no son protobuf válido o si
     * superan [MAX_FIELDS] campos (presupuesto compartido por toda la recursión).
     */
    fun decode(bytes: ByteArray): List<ProtoField>? = decode(bytes, 0, intArrayOf(MAX_FIELDS))

    /** [budget] se descuenta por campo; < 0 = agotado (todo el árbol devuelve null). */
    private fun decode(b: ByteArray, depth: Int, budget: IntArray): List<ProtoField>? {
        val out = ArrayList<ProtoField>()
        var i = 0
        fun varint(): Long? {
            var r = 0L
            var shift = 0
            while (i < b.size && shift < 70) {
                val x = b[i++].toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
            }
            return null
        }
        while (i < b.size) {
            if (--budget[0] < 0) return null
            val tag = varint() ?: return null
            val wt = (tag and 7).toInt()
            val num = tag ushr 3
            if (num < 1 || num > Int.MAX_VALUE) return null
            val v: ProtoValue = when (wt) {
                0 -> ProtoValue.Varint(varint() ?: return null)
                1 -> {
                    if (i + 8 > b.size) return null
                    var r = 0L
                    for (k in 7 downTo 0) r = (r shl 8) or (b[i + k].toLong() and 0xff)
                    i += 8
                    ProtoValue.Fixed64(r)
                }
                5 -> {
                    if (i + 4 > b.size) return null
                    var r = 0
                    for (k in 3 downTo 0) r = (r shl 8) or (b[i + k].toInt() and 0xff)
                    i += 4
                    ProtoValue.Fixed32(r)
                }
                2 -> {
                    val len = varint() ?: return null
                    if (len < 0 || len > b.size - i) return null
                    val sub = b.copyOfRange(i, i + len.toInt())
                    i += len.toInt()
                    classify(sub, depth, budget).also { if (budget[0] < 0) return null }
                }
                else -> return null
            }
            out += ProtoField(num.toInt(), wt, v)
        }
        return out
    }

    private fun classify(sub: ByteArray, depth: Int, budget: IntArray): ProtoValue.Bytes {
        if (sub.isEmpty()) return ProtoValue.Bytes(sub, "", null)
        val text = asText(sub)
        if (text != null) return ProtoValue.Bytes(sub, text, null)
        val nested = if (depth < MAX_DEPTH) decode(sub, depth + 1, budget) else null
        return ProtoValue.Bytes(sub, null, nested?.takeIf { it.isNotEmpty() })
    }

    private fun asText(b: ByteArray): String? {
        val s = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        for (c in s) if ((c.code < 0x20 && c != '\n' && c != '\r' && c != '\t') || c.code == 0x7f) return null
        return s
    }

    private const val MAX_GRPC_MESSAGES = 200
    private const val MAX_RENDER_CHARS = 1 shl 20
    private const val MAX_HEX_BYTES = 64
    private const val MAX_TEXT_CHARS = 16 shl 10

    /**
     * Divide un cuerpo gRPC (flag + longitud u32 + mensaje) en mensajes. La descompresión gzip
     * comparte un presupuesto TOTAL por cuerpo (no por mensaje) y hay un máximo de mensajes.
     */
    fun grpcMessages(body: ByteArray, gzip: Boolean = false): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var budget = NetLimits.MAX_BODY
        var i = 0
        while (i + 5 <= body.size && out.size < MAX_GRPC_MESSAGES) {
            val flag = body[i].toInt()
            val len = ((body[i + 1].toLong() and 0xff) shl 24) or ((body[i + 2].toLong() and 0xff) shl 16) or
                ((body[i + 3].toLong() and 0xff) shl 8) or (body[i + 4].toLong() and 0xff)
            i += 5
            if (len > body.size - i) break
            var msg = body.copyOfRange(i, i + len.toInt())
            i += len.toInt()
            if (flag == 1 && gzip && budget > 0) msg = BodyCodec.gunzip(msg, budget)?.bytes ?: msg
            budget -= msg.size
            out += msg
        }
        return out
    }

    fun renderGrpc(body: ByteArray, gzip: Boolean = false): String? {
        val msgs = grpcMessages(body, gzip)
        if (msgs.isEmpty()) return null
        val sb = StringBuilder()
        val budget = intArrayOf(MAX_FIELDS) // compartido por todos los mensajes del cuerpo
        for ((k, m) in msgs.withIndex()) {
            if (k > 0) sb.append("\n--- mensaje ---\n")
            val f = if (budget[0] >= 0) decode(m, 0, budget) else null
            if (f != null) render(f, 0, sb)
            else if (budget[0] < 0) { sb.append("(truncado: más de ").append(MAX_FIELDS).append(" campos) ").append(hex(m, MAX_HEX_BYTES)); break }
            else sb.append("(no es protobuf) ").append(hex(m, MAX_HEX_BYTES))
            if (sb.length > MAX_RENDER_CHARS) { sb.append("\n… (recortado)"); break }
        }
        return sb.toString()
    }

    private fun hex(b: ByteArray, max: Int): String {
        val sb = StringBuilder()
        val digits = "0123456789abcdef"
        for (k in 0 until minOf(b.size, max)) {
            sb.append(digits[(b[k].toInt() shr 4) and 15]).append(digits[b[k].toInt() and 15])
        }
        if (b.size > max) sb.append("… (").append(b.size).append(" bytes)")
        return sb.toString()
    }

    fun render(fields: List<ProtoField>, indent: Int = 0): String {
        val sb = StringBuilder()
        render(fields, indent, sb)
        return sb.toString()
    }

    private fun render(fields: List<ProtoField>, indent: Int, sb: StringBuilder) {
        val pad = "  ".repeat(indent)
        for (f in fields) {
            if (sb.length > MAX_RENDER_CHARS) return
            when (val v = f.value) {
                is ProtoValue.Varint -> sb.append(pad).append(f.number).append(": ").append(v.v).append('\n')
                is ProtoValue.Fixed32 -> sb.append(pad).append(f.number).append(": 0x").append("%08x".format(v.v)).append(" (fixed32)\n")
                is ProtoValue.Fixed64 -> sb.append(pad).append(f.number).append(": 0x").append("%016x".format(v.v)).append(" (fixed64)\n")
                is ProtoValue.Bytes -> when {
                    v.text != null -> sb.append(pad).append(f.number).append(": \"")
                        .append(if (v.text.length > MAX_TEXT_CHARS) v.text.substring(0, MAX_TEXT_CHARS) + "…" else v.text)
                        .append("\"\n")
                    v.nested != null -> {
                        sb.append(pad).append(f.number).append(" {\n")
                        render(v.nested, indent + 1, sb)
                        sb.append(pad).append("}\n")
                    }
                    else -> sb.append(pad).append(f.number).append(": bytes ").append(hex(v.bytes, MAX_HEX_BYTES)).append('\n')
                }
            }
        }
    }
}
