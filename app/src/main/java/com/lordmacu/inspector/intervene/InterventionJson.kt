package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.memory.MemoryJson
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.wire.InputValue

/** JSON de las respuestas de `bp`, `rule`, `net-rule` e `iv` (socket de consultas) y la gramática de `<valor>`. */
object InterventionJson {
    private fun cls(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')

    /** `<valor>`: JSON (`99`, `-3`, `1.5`, `true`, `null`, `"texto"`) o un handle (`#12` o `"#12"`). Lanza [IllegalArgumentException] en español. */
    fun parseValue(t: String): InputValue {
        val bad = IllegalArgumentException("Valor inválido «$t»: usa 99, 1.5, true, null, \"texto\" o #handle")
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            val inner = t.substring(1, t.length - 1)
            if (inner.startsWith("#") && inner.drop(1).toLongOrNull()?.let { it > 0 } == true) return InputValue.Handle(inner.drop(1).toLong())
            val sb = StringBuilder(); var i = 0
            while (i < inner.length) {
                val c = inner[i]
                if (c == '\\') {
                    if (i + 1 >= inner.length) throw bad
                    sb.append(when (val e = inner[i + 1]) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; '"', '\\', '/' -> e; else -> throw bad }); i += 2
                } else if (c == '"') throw bad else { sb.append(c); i++ }
            }
            return InputValue.Str(sb.toString())
        }
        return when {
            t == "null" -> InputValue.Null
            t == "true" || t == "false" -> InputValue.Z(t == "true")
            t.startsWith("#") -> InputValue.Handle(t.drop(1).toLongOrNull()?.takeIf { it > 0 } ?: throw bad)
            t.toIntOrNull() != null -> InputValue.I(t.toInt())
            t.toLongOrNull() != null -> InputValue.J(t.toLong())
            t.any { it == '.' || it == 'e' || it == 'E' } && t.toDoubleOrNull()?.let { it.isFinite() } == true -> InputValue.D(t.toDouble())
            else -> throw bad
        }
    }

    fun value(v: InputValue): String = when (v) {
        InputValue.Null -> "null"
        is InputValue.I -> v.v.toString()
        is InputValue.J -> v.v.toString()
        is InputValue.F -> v.v.toString()
        is InputValue.D -> v.v.toString()
        is InputValue.Z -> v.v.toString()
        is InputValue.C -> Json.quote(v.v.toString())
        is InputValue.B -> v.v.toString()
        is InputValue.S -> v.v.toString()
        is InputValue.Str -> Json.quote(v.v)
        is InputValue.Handle -> Json.quote("#${v.h}")
        is InputValue.Boxed -> value(v.inner)
        is InputValue.Bytes, is InputValue.Ints, is InputValue.Longs, is InputValue.Strings -> throw IllegalArgumentException("un arreglo literal no es un valor de regla")
    }

    private fun bp(id: Int, b: BreakpointSpec) =
        "{\"id\":$id,\"class\":${Json.quote(cls(b.classSig))},\"method\":${Json.quote(b.method)},\"sig\":${Json.quote(b.sig)},\"line\":${b.line}," +
            "\"once\":${b.once},\"main\":${b.mainOnly},\"timeoutMs\":${b.timeoutMs},\"cond\":${Json.quote(b.cond)}}"

    private fun rule(id: Int, r: ValueRuleSpec) =
        "{\"id\":$id,\"kind\":${Json.quote(if (r.action == 0) "return" else "arg")},\"class\":${Json.quote(cls(r.classSig))},\"method\":${Json.quote(r.method)}," +
            "\"sig\":${Json.quote(r.sig)},\"arg\":${r.argIndex},\"value\":${value(r.value)},\"cond\":${Json.quote(r.cond)},\"once\":${r.once}}"

    private fun net(id: Int, r: NetRuleSpec) =
        "{\"id\":$id,\"method\":${Json.quote(r.method.ifEmpty { "*" })},\"pattern\":${Json.quote(r.pattern)},\"status\":${r.status}," +
            "\"headers\":${r.headers.joinToString(",", "[", "]") { Json.quote(it.first + ": " + it.second) }},\"bodyBytes\":${r.body.size},\"once\":${r.once}}"

    /** Un hilo detenido; [remainingMs] lo calcula quien llama (el reloj del agente no es el del Inspector). */
    fun parked(p: ParkState, remainingMs: Long): String {
        val top = p.frames.firstOrNull()
        return "{\"parkId\":${p.parkId},\"bpId\":${p.bpId},\"thread\":${Json.quote(p.threadName.ifEmpty { "tid ${p.tid}" })},\"tid\":${p.tid}," +
            "\"method\":${Json.quote(top?.let { cls(it.cls) + "." + it.method } ?: "")},\"line\":${top?.line ?: -1},\"reason\":${p.reason},\"remainingMs\":$remainingMs," +
            "\"locals\":${p.locals.joinToString(",", "[", "]") { "{\"name\":${Json.quote(it.name)},\"type\":${Json.quote(it.sig)},\"slot\":${it.slot},\"value\":${MemoryJson.value(it.value)},\"handle\":${it.handle}}" }}}"
    }

    /** El plazo cuenta desde el disparo (receivedMs) o desde la última renovación; tope duro max(timeout, 5 min) desde el disparo (igual que el agente). */
    private fun remaining(p: ParkState, now: Long): Long {
        if (p.timeoutMs <= 0) return 0L
        val soft = p.timeoutMs.toLong() - (now - maxOf(p.receivedMs, p.renewedMs))
        val hard = maxOf(p.timeoutMs.toLong(), HOLD_CAP_MS) - (now - p.receivedMs)
        return maxOf(0L, minOf(soft, hard))
    }
    const val HOLD_CAP_MS = 300_000L

    fun parkedList(s: IvState, now: Long) = s.parked.values.joinToString(",", "[", "]") { parked(it, remaining(it, now)) }

    fun parkedOne(p: ParkState, now: Long) = parked(p, remaining(p, now))

    fun breakpoints(s: IvState) = s.breakpoints.entries.joinToString(",", "[", "]") { bp(it.key, it.value) }
    fun rules(s: IvState) = s.rules.entries.joinToString(",", "[", "]") { rule(it.key, it.value) }
    fun netRules(s: IvState) = s.netRules.entries.joinToString(",", "[", "]") { net(it.key, it.value) }

    /** `iv <pkg> status`. */
    fun state(s: IvState, now: Long) =
        "{\"allowed\":${s.allowed},\"caps\":${s.caps},\"pendingRelaunch\":${s.pendingRelaunch},\"breakpoints\":${breakpoints(s)},\"rules\":${rules(s)}," +
            "\"netRules\":${netRules(s)},\"parked\":${parkedList(s, now)}}"

    /** `iv <pkg> log`: [next] = última `seq` devuelta (para `--after`). */
    fun log(sessionId: Long, rows: List<IvLogRow>) =
        "{\"sessionId\":$sessionId,\"log\":${rows.joinToString(",", "[", "]") {
            "{\"seq\":${it.seq},\"ts\":${it.ts},\"tid\":${it.tid},\"kind\":${it.kind},\"ruleId\":${it.ruleId},\"objId\":${it.objId},\"detail\":${Json.quote(it.detail)}}"
        }},\"next\":${rows.lastOrNull()?.seq ?: 0}}"
}
