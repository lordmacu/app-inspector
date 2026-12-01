package com.lordmacu.inspector.daemon

data class AgentOptions(val uid: Int, val process: String, val traceFromStart: Boolean) {
    fun encode(): String = "uid=$uid;proc=$process;trace=${if (traceFromStart) 1 else 0}"
}
