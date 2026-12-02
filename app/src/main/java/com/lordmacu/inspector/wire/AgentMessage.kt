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

    /** Respuesta a un comando con `reqId` (protocolo v3, convención `reqId` de docs/protocol.md). */
    sealed interface Reply : AgentMessage { val reqId: Int }

    /**
     * Respuesta a HOOKS_ADD (protocolo v3). [status]: 0 ok, 1 rechazado (más de 64 líneas), 2 sin breakpoints.
     * [results] en el orden pedido.
     */
    data class HooksResult(override val reqId: Int, val status: Int, val results: List<HookAddResult>) : Reply

    /** Conjunto COMPLETO de librerías nativas de red (protocolo v3, 0x0A); el último reemplaza al anterior. */
    data class NativeLibs(val libs: List<NativeLib>) : AgentMessage

    /** Tipo que esta versión no conoce (protocolo más nuevo): se salta y se cuenta, nunca tumba la sesión. */
    class Unknown(val type: Int, val payload: ByteArray) : AgentMessage {
        override fun toString() = "Unknown(type=0x%02x, ${payload.size} bytes)".format(type)
    }

    companion object {
        /** Versión máxima del protocolo que entiende el Inspector (HELLO.version). Ver docs/protocol.md. */
        const val PROTOCOL_VERSION = 3
    }
}

/** Una línea de HOOKS_ADD. [state]: 0 instalado, 1 pendiente, 2 no disponible, 3 línea inválida (`hookId` 0xFFFF). */
data class HookAddResult(val hookId: Int, val state: Int)

/** [kind]: 1 flutter, 2 dart-aot, 3 cronet, 4 ssl-propio, 5 unity, 6 webview; otro (agente más nuevo) = "nativa". */
data class NativeLib(val kind: Int, val name: String, val path: String) {
    val kindLabel: String get() = when (kind) {
        1 -> "flutter"; 2 -> "dart-aot"; 3 -> "cronet"; 4 -> "ssl-propio"; 5 -> "unity"; 6 -> "webview"; else -> "nativa"
    }
}
