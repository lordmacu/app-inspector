package com.lordmacu.inspector.wire

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Valor de entrada (`ivalue`, https://lordmacu.github.io/app-inspector/guias/protocolo/): sus `kind` son un espacio propio, no los tags de `HOOK`. */
sealed interface InputValue {
    data object Null : InputValue
    data class I(val v: Int) : InputValue
    data class J(val v: Long) : InputValue
    data class F(val v: Float) : InputValue
    data class D(val v: Double) : InputValue
    data class Z(val v: Boolean) : InputValue
    data class C(val v: Char) : InputValue
    data class B(val v: Byte) : InputValue
    data class S(val v: Short) : InputValue
    data class Str(val v: String) : InputValue
    data class Handle(val h: Long) : InputValue
    /** Un nivel: adentro solo un primitivo. */
    data class Boxed(val classSig: String, val inner: InputValue) : InputValue
    /** Arreglos literales (solo argumentos de CALL): el agente los crea con JNI. */
    class Bytes(val v: ByteArray) : InputValue
    class Ints(val v: IntArray) : InputValue
    class Longs(val v: LongArray) : InputValue
    class Strings(val v: List<String>) : InputValue
}

object InputValueCodec {
    private fun isPrimitive(v: InputValue) = v is InputValue.I || v is InputValue.J || v is InputValue.F ||
        v is InputValue.D || v is InputValue.Z || v is InputValue.C || v is InputValue.B || v is InputValue.S

    /** Clase boxed de java.lang <-> primitivo interior (igual que boxMatches de ivwire.cpp). */
    private fun boxMatches(sig: String, inner: InputValue) = when (sig) {
        "Ljava/lang/Integer;" -> inner is InputValue.I
        "Ljava/lang/Long;" -> inner is InputValue.J
        "Ljava/lang/Float;" -> inner is InputValue.F
        "Ljava/lang/Double;" -> inner is InputValue.D
        "Ljava/lang/Boolean;" -> inner is InputValue.Z
        "Ljava/lang/Character;" -> inner is InputValue.C
        "Ljava/lang/Byte;" -> inner is InputValue.B
        "Ljava/lang/Short;" -> inner is InputValue.S
        else -> false
    }

    fun encode(v: InputValue, out: ByteArrayOutputStream) {
        val b = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        fun put(kind: Int, f: ByteBuffer.() -> Unit) {
            b.clear(); b.put(kind.toByte()); b.f(); out.write(b.array(), 0, b.position())
        }
        when (v) {
            InputValue.Null -> put(0) {}
            is InputValue.I -> put(1) { putInt(v.v) }
            is InputValue.J -> put(2) { putLong(v.v) }
            is InputValue.F -> put(3) { putFloat(v.v) }
            is InputValue.D -> put(4) { putDouble(v.v) }
            is InputValue.Z -> put(5) { put(if (v.v) 1 else 0) }
            is InputValue.C -> put(6) { putShort(v.v.code.toShort()) }
            is InputValue.B -> put(7) { put(v.v) }
            is InputValue.S -> put(8) { putShort(v.v) }
            is InputValue.Str -> { put(9) {}; str(v.v, out) }
            is InputValue.Handle -> put(10) { putLong(v.h) }
            is InputValue.Boxed -> {
                require(isPrimitive(v.inner) && boxMatches(v.classSig, v.inner)) { "boxed: la clase ${v.classSig} no cuadra con ${v.inner}" }
                put(11) {}; str(v.classSig, out); encode(v.inner, out)
            }
            is InputValue.Bytes -> { put(12) { putInt(v.v.size) }; out.write(v.v) }
            is InputValue.Ints -> { put(13) { putInt(v.v.size) }; v.v.forEach { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(it).array()) } }
            is InputValue.Longs -> { put(14) { putInt(v.v.size) }; v.v.forEach { out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(it).array()) } }
            is InputValue.Strings -> { put(15) { putInt(v.v.size) }; v.v.forEach { str(it, out) } }
        }
    }

    private fun str(s: String, out: ByteArrayOutputStream) {
        val raw = s.toByteArray(Charsets.UTF_8)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(raw.size).array()); out.write(raw)
    }

    /** El buffer debe ser little-endian. Lanza [ProtocolException] ante datos inválidos o cortos. */
    fun decode(b: ByteBuffer): InputValue = decode(b, 0)

    private fun decode(b: ByteBuffer, depth: Int): InputValue = try {
        when (val k = b.get().toInt() and 0xFF) {
            0 -> InputValue.Null
            1 -> InputValue.I(b.int)
            2 -> InputValue.J(b.long)
            3 -> InputValue.F(b.float)
            4 -> InputValue.D(b.double)
            5 -> InputValue.Z(when (b.get().toInt()) { 0 -> false; 1 -> true; else -> throw ProtocolException("boolean inválido") })
            6 -> InputValue.C((b.short.toInt() and 0xFFFF).toChar())
            7 -> InputValue.B(b.get())
            8 -> InputValue.S(b.short)
            9 -> InputValue.Str(WireDecoder.str(b))
            10 -> InputValue.Handle(b.long)
            11 -> {
                if (depth > 0) throw ProtocolException("boxed anidado")
                val sig = WireDecoder.str(b)
                val inner = decode(b, depth + 1)
                if (!isPrimitive(inner) || !boxMatches(sig, inner)) throw ProtocolException("boxed: clase y primitivo no cuadran")
                InputValue.Boxed(sig, inner)
            }
            else -> throw ProtocolException("tipo de ivalue desconocido: $k")
        }
    } catch (e: java.nio.BufferUnderflowException) {
        throw ProtocolException("ivalue corto")
    }
}
