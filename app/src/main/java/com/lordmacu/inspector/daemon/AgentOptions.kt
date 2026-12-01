package com.lordmacu.inspector.daemon

data class AgentOptions(
    val uid: Int,
    val process: String,
    val traceFromStart: Boolean,
    val include: List<String> = emptyList(),
) {
    fun encode(): String = "uid=$uid;proc=$process;trace=${if (traceFromStart) 1 else 0}" +
        if (include.isEmpty()) "" else ";inc=" + include.joinToString(",")

    companion object {
        const val MAX_INCLUDE = 32
        private val PREFIX = Regex("^[A-Za-z0-9_.$]{1,128}$")

        /** Prefijos que viajan dentro del wrap script (entre comillas simples): solo este alfabeto. */
        fun validInclude(p: List<String>): Boolean = p.size <= MAX_INCLUDE && p.all { PREFIX.matches(it) }
    }
}
