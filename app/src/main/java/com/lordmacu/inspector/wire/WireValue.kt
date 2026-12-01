package com.lordmacu.inspector.wire

sealed interface WireValue {
    data object Void : WireValue
    data object Null : WireValue
    data class IntV(val v: Int) : WireValue
    data class LongV(val v: Long) : WireValue
    data class FloatV(val v: Float) : WireValue
    data class DoubleV(val v: Double) : WireValue
    data class BoolV(val v: Boolean) : WireValue
    data class CharV(val v: Char) : WireValue
    data class Str(val text: String, val truncated: Boolean) : WireValue
    data class Obj(val classSig: String, val hash: Int) : WireValue
    data class Arr(val classSig: String, val length: Int, val hash: Int) : WireValue
    data class Boxed(val classSig: String, val value: WireValue) : WireValue
    data object Unreadable : WireValue

    /**
     * BYTES (v2): [data] son los primeros bytes; [totalLen] el largo original (u32 sin signo en el cable);
     * [truncated] si el agente cortó.
     */
    class Bytes(val data: ByteArray, val truncated: Boolean, val totalLen: Long) : WireValue {
        override fun equals(other: Any?) = other is Bytes && truncated == other.truncated &&
            totalLen == other.totalLen && data.contentEquals(other.data)

        override fun hashCode() = (data.contentHashCode() * 31 + truncated.hashCode()) * 31 + totalLen.hashCode()

        override fun toString() = "Bytes(${data.size} de $totalLen${if (truncated) ", truncado" else ""})"
    }
}
