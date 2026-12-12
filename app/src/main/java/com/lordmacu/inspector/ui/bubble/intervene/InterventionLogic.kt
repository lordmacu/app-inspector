package com.lordmacu.inspector.ui.bubble.intervene

import com.lordmacu.inspector.intervene.BreakpointSpec
import com.lordmacu.inspector.intervene.InterventionException
import com.lordmacu.inspector.intervene.IvState
import com.lordmacu.inspector.intervene.NetRuleSpec
import com.lordmacu.inspector.intervene.ParkState
import com.lordmacu.inspector.intervene.ValueRuleSpec
import com.lordmacu.inspector.store.InterventionStore
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.IvLocal
import com.lordmacu.inspector.wire.TextFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Lógica pura de la pestaña Intervenir (sin Compose ni Android): textos, validación y conteos. */

private fun plural(n: Int, one: String, many: String) = "$n " + if (n == 1) one else many

/** `Calculo.doble`: clase sin paquete y método con el nombre real (si hay mapping). */
internal fun methodLabel(classSig: String, method: String, names: NameResolver): String {
    val real = names.def(AgentMessage.MethodDef(0, classSig, method, "")).name
    return names.cls(classSig).substringAfterLast('.') + "." + real
}

/** "En pausa: main en Calculo.doble (línea 12) — sigue sola en 17 s". [nowMs] es reloj de pared (como `receivedMs`). */
internal fun bannerText(p: ParkState, names: NameResolver, nowMs: Long): String {
    val top = p.frames.firstOrNull()
    val where = top?.let { methodLabel(it.cls, it.method, names) + if (it.line >= 0) " (línea ${it.line})" else "" } ?: "un método desconocido"
    val th = p.threadName.ifEmpty { "hilo ${p.tid}" }
    val tail = if (p.timeoutMs <= 0) "" else {
        val left = ((p.timeoutMs - (nowMs - p.receivedMs) + 999) / 1000).coerceAtLeast(0)
        " — sigue sola en $left s"
    }
    return "En pausa: $th en $where$tail"
}

/** "Intervención: 2 reglas · 1 punto · 1 en pausa"; null si no hay nada activo. */
internal fun indicatorText(s: IvState): String? {
    val parts = listOfNotNull(
        (s.rules.size + s.netRules.size).takeIf { it > 0 }?.let { plural(it, "regla", "reglas") },
        s.breakpoints.size.takeIf { it > 0 }?.let { plural(it, "punto", "puntos") },
        s.parked.size.takeIf { it > 0 }?.let { "$it en pausa" },
    )
    return if (parts.isEmpty()) null else "Intervención: " + parts.joinToString(" · ")
}

internal fun valueText(v: InputValue): String = when (v) {
    InputValue.Null -> "null"
    is InputValue.I -> v.v.toString()
    is InputValue.J -> v.v.toString()
    is InputValue.F -> v.v.toString()
    is InputValue.D -> v.v.toString()
    is InputValue.Z -> v.v.toString()
    is InputValue.C -> "'" + v.v + "'"
    is InputValue.B -> v.v.toString()
    is InputValue.S -> v.v.toString()
    is InputValue.Str -> "\"" + v.v + "\""
    is InputValue.Handle -> "#" + v.h
    is InputValue.Boxed -> valueText(v.inner)
    is InputValue.Bytes, is InputValue.Ints, is InputValue.Longs, is InputValue.Strings -> "arreglo"
}

/** "#1 Calculo.doble → devolver 99 (12 veces)". */
internal fun ruleRow(id: Int, r: ValueRuleSpec, names: NameResolver, hits: Int): String {
    val what = if (r.action == 0) "devolver ${valueText(r.value)}" else "argumento ${r.argIndex} = ${valueText(r.value)}"
    val extra = (if (r.cond.isNotEmpty()) " · si ${r.cond}" else "") + (if (r.once) " · una vez" else "")
    return "#$id ${methodLabel(r.classSig, r.method, names)} → $what (${plural(hits, "vez", "veces")})$extra"
}

internal fun bpRow(id: Int, b: BreakpointSpec, names: NameResolver, pending: Boolean): String {
    val parts = listOfNotNull(
        if (b.line >= 0) "línea ${b.line}" else null,
        if (b.cond.isNotEmpty()) "si ${b.cond}" else null,
        if (b.once) "una vez" else null,
        if (b.mainOnly) "solo el hilo principal" else null,
        if (b.timeoutMs > 0) "máx ${b.timeoutMs / 1000} s" else null,
        if (pending) "pendiente: la clase o el método aún no están cargados" else null,
    )
    return "#$id ${methodLabel(b.classSig, b.method, names)}" + if (parts.isEmpty()) "" else " · " + parts.joinToString(" · ")
}

internal fun netRuleRow(id: Int, r: NetRuleSpec, hits: Int): String =
    "#$id ${r.method.ifEmpty { "*" }} ${r.pattern} → ${r.status} (${plural(hits, "vez", "veces")})" + if (r.once) " · una vez" else ""

private val timeFmt = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.ROOT) }

// detalle del agente: "Lcom/x/Calculo;.doble(I)I[ argN] → valor"
private val valueDetail = Regex("""^(L[^;]*;)\.([^(\s]+)\S*(?: arg(\d+))? → (.*)$""", RegexOption.DOT_MATCHES_ALL)

/** "14:02:11 · devolvió 99 en Calculo.doble". [IvLogRow.ts] es reloj de pared (lo pone el repositorio al recibir). */
internal fun ivLogRow(e: IvLogRow, names: NameResolver): String {
    val time = timeFmt.get()!!.format(Date(e.ts))
    val m = valueDetail.matchEntire(e.detail)
    val d = e.detail
    val text = when (e.kind) {
        0 -> if (m != null) "devolvió ${m.groupValues[4]} en ${methodLabel(m.groupValues[1], m.groupValues[2], names)}" else "devolvió un valor: $d"
        1 -> if (m != null) "cambió el argumento ${m.groupValues[3].ifEmpty { "?" }} a ${m.groupValues[4]} en ${methodLabel(m.groupValues[1], m.groupValues[2], names)}" else "cambió un argumento: $d"
        2 -> "cambió un local: ${d.removePrefix("set-local ")}"
        3 -> "sirvió una respuesta modificada (regla #${e.ruleId})"
        4 -> "bajó la conexión a HTTP/1.1 para poder modificarla" + if (d.isEmpty()) "" else ": $d"
        5 -> "el hilo principal espera a un hilo en pausa" + if (d.isEmpty()) "" else ": $d"
        6 -> "no se pausó: ya hay 4 hilos en pausa"
        7 -> "llamada externa: $d"
        8 -> "la regla #${e.ruleId} no se aplicó: $d"
        9 -> "forzó el retorno del marco 0: $d"
        InterventionStore.LOG_UNDO_ALL -> d.ifEmpty { "deshacer todo" }
        else -> "evento ${e.kind}: $d"
    }
    return "$time · $text"
}

/** Cuántas veces actuó cada regla (devolvió / cambió argumento / sirvió respuesta) según el registro. */
internal fun hitCounts(rows: List<IvLogRow>, into: MutableMap<Int, Int> = HashMap()): MutableMap<Int, Int> {
    for (r in rows) if (r.kind in 0..1 || r.kind == 3) into.merge(r.ruleId, 1, Int::plus)
    return into
}

/** Principal = tid igual al pid; sin el pid (0) se reconoce por el nombre "main". */
internal fun mainAnrWarning(p: ParkState, pid: Int = 0): String? =
    if ((pid != 0 && p.tid == pid) || (pid == 0 && p.threadName == "main")) "Android puede mostrar «La app no responde»: elige Esperar" else null

private val STRINGISH = setOf("Ljava/lang/String;", "String", "Ljava/lang/Object;", "Object", "Ljava/lang/CharSequence;", "CharSequence")

/** Primitivo de una firma/tipo (`I`, `int`…) o null si es de referencia. */
internal fun primitiveOf(type: String): Char? = when (type) {
    "I", "int" -> 'I'; "J", "long" -> 'J'; "Z", "boolean" -> 'Z'; "F", "float" -> 'F'; "D", "double" -> 'D'
    "C", "char" -> 'C'; "B", "byte" -> 'B'; "S", "short" -> 'S'
    else -> null
}

/** "99" + "I" → I(99); `"mundo"` + String → Str; "null"; "#12" → Handle. Lanza [InterventionException] en español. */
internal fun parseValueText(text: String, type: String): InputValue {
    val t = text.trim()
    fun bad(what: String): Nothing = throw InterventionException("«$t» no es $what")
    when (primitiveOf(type)) {
        'I' -> return InputValue.I(t.toIntOrNull() ?: bad("un entero (int)"))
        'J' -> return InputValue.J(t.toLongOrNull() ?: bad("un entero largo (long)"))
        'S' -> return InputValue.S(t.toShortOrNull() ?: bad("un entero corto (short, -32768 a 32767)"))
        'B' -> return InputValue.B(t.toByteOrNull() ?: bad("un byte (-128 a 127)"))
        'F' -> return InputValue.F(t.toFloatOrNull()?.takeIf { it.isFinite() } ?: bad("un decimal (float)"))
        'D' -> return InputValue.D(t.toDoubleOrNull()?.takeIf { it.isFinite() } ?: bad("un decimal (double)"))
        'Z' -> return InputValue.Z(when (t) { "true" -> true; "false" -> false; else -> bad("true ni false") })
        'C' -> {
            val c = if (t.length == 3 && t[0] == '\'' && t[2] == '\'') t[1].toString() else t
            return InputValue.C(c.singleOrNull() ?: bad("un solo carácter"))
        }
        else -> {}
    }
    if (t == "null") return InputValue.Null
    if (t.startsWith("#")) return InputValue.Handle(t.substring(1).toLongOrNull()?.takeIf { it > 0 } ?: bad("un identificador de objeto (#número)"))
    if (t.length >= 2 && t.first() == '"' && t.last() == '"') {
        if (type !in STRINGISH) throw InterventionException("Este tipo no admite texto: usa null o #número")
        return InputValue.Str(t.substring(1, t.length - 1))
    }
    throw InterventionException("Escribe el valor entre comillas (\"texto\"), null o #número (objeto)")
}

/** Un local de un marco: `n (I) = 3  #handle`. */
internal fun localLine(l: IvLocal): String =
    "${l.name.ifEmpty { "v${l.slot}" }} (${l.sig}) = " + TextFormat.value(l.value) + if (l.handle != 0L) "  #${l.handle}" else ""

/** Parámetros y retorno de una firma JVM: `(I[Ljava/lang/String;J)V` → ([I, [Ljava/lang/String;, J], V). null si no es una firma. */
internal fun sigParts(sig: String): Pair<List<String>, String>? {
    if (!sig.startsWith("(")) return null
    val close = sig.indexOf(')')
    if (close < 0 || close == sig.length - 1) return null
    val out = ArrayList<String>()
    var i = 1
    while (i < close) {
        val start = i
        while (i < close && sig[i] == '[') i++
        if (i >= close) return null
        i = if (sig[i] == 'L') sig.indexOf(';', i).let { if (it < 0 || it >= close) return null else it + 1 } else i + 1
        out += sig.substring(start, i)
    }
    return out to sig.substring(close + 1)
}

/** Tipo supuesto mientras no se conoce la firma: lo que parece el texto (entero, decimal, booleano o referencia). */
internal fun inferType(text: String): String {
    val t = text.trim()
    return when {
        t.toIntOrNull() != null -> "I"
        t.toLongOrNull() != null -> "J"
        t.toDoubleOrNull() != null -> "D"
        t == "true" || t == "false" -> "Z"
        else -> "Ljava/lang/String;"
    }
}

/** Mensaje de error en español del valor [text] para [type] (null = válido; el tipo se infiere si no se conoce). */
internal fun valueError(text: String, type: String?): String? =
    if (text.isBlank()) null else try { parseValueText(text, type ?: inferType(text)); null } catch (e: InterventionException) { e.message }

/** Lo que otra pestaña (Traza, Red) le pide a Intervenir: formulario ya relleno. */
internal sealed interface IvDraft {
    /** Método tal cual lo dio el agente (nombres posiblemente ofuscados). */
    data class Bp(val classSig: String, val method: String, val sig: String) : IvDraft
    data class Rule(val classSig: String, val method: String, val sig: String, val action: Int) : IvDraft
    data class Net(val spec: NetRuleSpec) : IvDraft
}
