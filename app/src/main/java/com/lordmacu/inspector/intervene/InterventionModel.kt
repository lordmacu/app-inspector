package com.lordmacu.inspector.intervene

/** Parcial (la Task 6 lo completa al integrar): solo lo que necesita HttpResponseBuilder.fromExchange. */
class NetRuleSpec(
    val method: String, // "" = cualquiera
    val pattern: String,
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val once: Boolean = false,
) {
    init {
        // Mismos topes que parseIvCmd (kMaxNetPattern / kMaxHttpMethod): el glob corre en el hilo de la app.
        require(pattern.toByteArray(Charsets.UTF_8).size <= MAX_PATTERN_BYTES) { "el patrón supera los $MAX_PATTERN_BYTES bytes" }
        require(method.toByteArray(Charsets.UTF_8).size <= MAX_METHOD_BYTES) { "el método HTTP supera los $MAX_METHOD_BYTES bytes" }
    }

    // Igualdad por contenido (el cuerpo es un ByteArray): sin esto un StateFlow no deduplica y los tests comparan por referencia.
    fun copy(
        method: String = this.method, pattern: String = this.pattern, status: Int = this.status,
        headers: List<Pair<String, String>> = this.headers, body: ByteArray = this.body, once: Boolean = this.once,
    ) = NetRuleSpec(method, pattern, status, headers, body, once)

    override fun equals(other: Any?) = other is NetRuleSpec && method == other.method && pattern == other.pattern &&
        status == other.status && headers == other.headers && body.contentEquals(other.body) && once == other.once

    override fun hashCode() = listOf(method, pattern, status, headers, body.contentHashCode(), once).hashCode()

    override fun toString() = "NetRuleSpec($method $pattern -> $status, ${body.size} bytes, once=$once)"

    companion object {
        const val MAX_PATTERN_BYTES = 2048
        const val MAX_METHOD_BYTES = 16
    }
}
