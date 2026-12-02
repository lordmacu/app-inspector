package com.lordmacu.inspector.intervene

/** Parcial (la Task 6 lo completa al integrar): solo lo que necesita HttpResponseBuilder.fromExchange. */
data class NetRuleSpec(
    val method: String, // "" = cualquiera
    val pattern: String,
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val once: Boolean = false,
)
