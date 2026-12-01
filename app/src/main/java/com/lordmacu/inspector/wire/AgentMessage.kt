package com.lordmacu.inspector.wire

sealed interface AgentMessage {
    data class Hello(val version: Int, val pid: Int, val processName: String, val captureOn: Boolean) : AgentMessage
    data class MethodDef(val key: Long, val classSig: String, val name: String, val sig: String) : AgentMessage
    data class ThreadName(val tid: Int, val name: String) : AgentMessage
    data class Enter(val ts: Long, val tid: Int, val depth: Int, val key: Long, val args: List<WireValue>) : AgentMessage
    data class Exit(val ts: Long, val tid: Int, val depth: Int, val key: Long, val threw: Boolean, val value: WireValue) : AgentMessage
    data class Dropped(val total: Long) : AgentMessage

    /** Tipo que esta versión no conoce (protocolo más nuevo): se salta y se cuenta, nunca tumba la sesión. */
    class Unknown(val type: Int, val payload: ByteArray) : AgentMessage {
        override fun toString() = "Unknown(type=0x%02x, ${payload.size} bytes)".format(type)
    }

    companion object {
        /** Versión máxima del protocolo que entiende el Inspector (HELLO.version). Ver docs/protocol.md. */
        const val PROTOCOL_VERSION = 1
    }
}
