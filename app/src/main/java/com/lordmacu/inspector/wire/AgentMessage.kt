package com.lordmacu.inspector.wire

/** Prefijo con el que el agente anuncia un gancho que no pudo armar (agent/src/hooktable.h kUnavailablePrefix). */
const val UNAVAILABLE_PREFIX = "(no disponible) "

/** Prefijo de un gancho apagado por una opción del agente (exc=...; hooktable.h kDisabledPrefix): no cambia en la sesión. */
const val DISABLED_PREFIX = "(desactivado) "

sealed interface AgentMessage {
    data class Hello(val version: Int, val pid: Int, val processName: String, val captureOn: Boolean) : AgentMessage
    data class MethodDef(val key: Long, val classSig: String, val name: String, val sig: String) : AgentMessage
    data class ThreadName(val tid: Int, val name: String) : AgentMessage
    data class Enter(val ts: Long, val tid: Int, val depth: Int, val key: Long, val args: List<WireValue>) : AgentMessage
    data class Exit(val ts: Long, val tid: Int, val depth: Int, val key: Long, val threw: Boolean, val value: WireValue) : AgentMessage
    /** Descartes acumulados. v1 solo trae el total (todo es traza); v2 trae el desglose por canal. */
    data class Dropped(val total: Long, val trace: Long = total, val hooks: Long = 0) : AgentMessage

    /** Definición de un gancho (protocolo v2): llega antes de sus [Hook]. */
    data class HookDef(val hookId: Int, val category: String, val name: String) : AgentMessage

    /** Evento de un gancho (protocolo v2). [phase]: 0 entrada, 1 retorno. [objId]: identidad del socket/objeto. */
    data class Hook(
        val ts: Long, val tid: Int, val hookId: Int, val phase: Int, val objId: Long, val values: List<WireValue>,
    ) : AgentMessage

    /** Tipo que esta versión no conoce (protocolo más nuevo): se salta y se cuenta, nunca tumba la sesión. */
    class Unknown(val type: Int, val payload: ByteArray) : AgentMessage {
        override fun toString() = "Unknown(type=0x%02x, ${payload.size} bytes)".format(type)
    }

    companion object {
        /** Versión máxima del protocolo que entiende el Inspector (HELLO.version). Ver docs/protocol.md. */
        const val PROTOCOL_VERSION = 2
    }
}
