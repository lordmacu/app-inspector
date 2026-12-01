package com.lordmacu.inspector.wire

sealed interface AgentMessage {
    data class Hello(val version: Int, val pid: Int, val processName: String, val captureOn: Boolean) : AgentMessage
    data class MethodDef(val key: Long, val classSig: String, val name: String, val sig: String) : AgentMessage
    data class ThreadName(val tid: Int, val name: String) : AgentMessage
    data class Enter(val ts: Long, val tid: Int, val depth: Int, val key: Long, val args: List<WireValue>) : AgentMessage
    data class Exit(val ts: Long, val tid: Int, val depth: Int, val key: Long, val threw: Boolean, val value: WireValue) : AgentMessage
    data class Dropped(val total: Long) : AgentMessage
}
