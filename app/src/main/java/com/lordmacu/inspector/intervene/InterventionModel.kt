package com.lordmacu.inspector.intervene

import android.util.Base64
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.IvFrameInfo
import com.lordmacu.inspector.wire.IvLocal
import org.json.JSONArray
import org.json.JSONObject

/** Regla de red: sirve [status]/[headers]/[body] a las peticiones que casen con [method] y [pattern]. */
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
        const val MAX_PATTERN_BYTES = 512
        const val MAX_METHOD_BYTES = 16
    }
}

data class BreakpointSpec(
    val classSig: String, val method: String, val sig: String, val line: Int = -1, val once: Boolean = false,
    val mainOnly: Boolean = false, val timeoutMs: Int = 0, val cond: String = "", val action: BpAction? = null,
)

/** Acción automática de un breakpoint (G3): al dispararse y pasar la condición, se ejecuta en el propio hilo y continúa (sin pausar). */
sealed class BpAction {
    data class SetLocal(val depth: Int, val slot: Int, val value: InputValue) : BpAction()
    data class ForceReturn(val value: InputValue) : BpAction()
}

/** [action] 0 devolver [value] sin ejecutar el método, 1 reemplazar el argumento [argIndex]. */
data class ValueRuleSpec(
    val classSig: String, val method: String, val sig: String, val action: Int, val argIndex: Int, val value: InputValue,
    val cond: String = "", val once: Boolean = false,
)

data class ParkState(
    val parkId: Int, val bpId: Int, val tid: Int, val threadName: String, val reason: Int, val since: Long, val timeoutMs: Int,
    val frames: List<IvFrameInfo>, val locals: List<IvLocal>, val thisHandle: Long,
    /** Hora del Inspector (reloj de [InterventionRepo]) en que llegó: el `ts` del agente es de otro reloj. */
    val receivedMs: Long = 0L,
    /** Última renovación del plazo (`hold`); 0 = nunca. */
    val renewedMs: Long = 0L,)

data class IvState(
    val allowed: Boolean = false, val caps: Int = 0,
    val breakpoints: Map<Int, BreakpointSpec> = emptyMap(), val rules: Map<Int, ValueRuleSpec> = emptyMap(),
    val netRules: Map<Int, NetRuleSpec> = emptyMap(), val parked: Map<Int, ParkState> = emptyMap(),
    /** El permiso está dado pero el agente de esta conexión no anunció INTERVENE: hay que relanzar la app. */
    val pendingRelaunch: Boolean = false,
    /** Puntos de parada aceptados pero aún sin instalar (la clase o el método no están cargados: `ReplyStatus.count` 0). */
    val bpPending: Set<Int> = emptySet(),
)

/** Error de intervención con mensaje listo para mostrar (en español). */
class InterventionException(msg: String) : Exception(msg)

/** Marca de un intercambio HTTP que no es el real: lo sirvió la regla [ruleId]. */
data class IvMark(val ruleId: Int, val note: String)

/** `spec` de `iv_rules`: JSON con claves en inglés (el cuerpo de red va en base64). */
internal object SpecJson {
    fun value(v: InputValue): JSONObject = when (v) {
        InputValue.Null -> JSONObject().put("t", "null")
        is InputValue.I -> JSONObject().put("t", "int").put("v", v.v)
        is InputValue.J -> JSONObject().put("t", "long").put("v", v.v)
        is InputValue.F -> JSONObject().put("t", "float").put("v", v.v.toDouble())
        is InputValue.D -> JSONObject().put("t", "double").put("v", v.v)
        is InputValue.Z -> JSONObject().put("t", "bool").put("v", v.v)
        is InputValue.C -> JSONObject().put("t", "char").put("v", v.v.toString())
        is InputValue.B -> JSONObject().put("t", "byte").put("v", v.v.toInt())
        is InputValue.S -> JSONObject().put("t", "short").put("v", v.v.toInt())
        is InputValue.Str -> JSONObject().put("t", "str").put("v", v.v)
        is InputValue.Handle -> JSONObject().put("t", "handle").put("v", v.h)
        is InputValue.Boxed -> JSONObject().put("t", "boxed").put("cls", v.classSig).put("v", value(v.inner))
        is InputValue.Bytes, is InputValue.Ints, is InputValue.Longs, is InputValue.Strings -> throw IllegalArgumentException("un arreglo literal no es un valor de regla")
    }

    fun of(b: BreakpointSpec): String = JSONObject().put("classSig", b.classSig).put("method", b.method).put("sig", b.sig).put("line", b.line)
        .put("once", b.once).put("mainOnly", b.mainOnly).put("timeoutMs", b.timeoutMs).put("cond", b.cond).toString()

    fun of(r: ValueRuleSpec): String = JSONObject().put("classSig", r.classSig).put("method", r.method).put("sig", r.sig).put("action", r.action)
        .put("argIndex", r.argIndex).put("value", value(r.value)).put("cond", r.cond).put("once", r.once).toString()

    fun of(r: NetRuleSpec): String = JSONObject().put("method", r.method).put("pattern", r.pattern).put("status", r.status)
        .put("headers", JSONArray(r.headers.map { JSONArray(listOf(it.first, it.second)) }))
        .put("body", Base64.encodeToString(r.body, Base64.NO_WRAP)).put("once", r.once).toString()

    fun frames(f: List<IvFrameInfo>): String = JSONArray(f.map {
        JSONObject().put("cls", it.cls).put("method", it.method).put("sig", it.sig).put("location", it.location).put("line", it.line)
    }).toString()
}
