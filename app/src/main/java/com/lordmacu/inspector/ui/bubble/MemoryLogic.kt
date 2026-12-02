package com.lordmacu.inspector.ui.bubble

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CaptureRow
import com.lordmacu.inspector.service.CaptureLive
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.CopyField
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Lógica pura de la pestaña Memoria (sin Compose salvo AnnotatedString). Los nombres reales llegan por NameResolver.

typealias HeapObj = AgentMessage.HeapObject

// ---------- Fuente de datos (la implementa AgentRpc/MemoryRepo de 7a/7b; toda llamada es cancelable) ----------

/** Respuesta con lo que hay que avisar: [truncated] = el agente cortó por tamaño (status 5), [total] = cuántos había. */
data class MemReply<T>(val value: T, val truncated: Boolean = false, val pauseNs: Long = 0, val total: Long? = null)

/**
 * Fallo del agente con su `REPLY_STATUS` (1 ocupado … 6 argumento inválido). El status 5 (truncado) NO se lanza:
 * llega como datos parciales en [MemReply.truncated]; lanzarlo descartaría lo recibido.
 */
class MemorySourceException(val status: Int, message: String? = null) : Exception(message)

data class TextOptions(
    val pattern: String, val ignoreCase: Boolean = false, val hex: Boolean = false,
    val inString: Boolean = true, val inChars: Boolean = true, val inBytes: Boolean = true,
) {
    /** Bits de `dónde` del cable: 1 String, 2 char[], 4 byte[]. */
    val where get() = (if (inString) 1 else 0) or (if (inChars) 2 else 0) or (if (inBytes) 4 else 0)
    val valid get() = where != 0 && pattern.isNotEmpty() && (!hex || pattern.filterNot { it.isWhitespace() }.let { h ->
        h.isNotEmpty() && h.length % 2 == 0 && h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    })
}

/** Coincidencia de texto: [text] es el extracto crudo, [start]..[end] la coincidencia dentro de él (sin los "…"). */
data class TextHit(
    val text: String, val start: Int, val end: Int, val cutBefore: Boolean, val cutAfter: Boolean,
    val obj: HeapObj, val retainers: List<HeapRef>,
    /** El agente no mandó todos los retenedores de esta coincidencia (más de 8 o tiempo agotado). */
    val retainersPartial: Boolean = false,
)

data class CaptureEntry(
    val tsMs: Long, val isReturn: Boolean, val methodKey: String, val copy: ObjCopy,
    val omitted: Long = 0, val trimmed: Long = 0,
)

data class Growth(val classSig: String, val dCount: Long, val dBytes: Long, val isNew: Boolean)
data class GrowthRow(val classSig: String, val name: String, val text: String, val isNew: Boolean)

interface MemorySource {
    /** Bits de AGENT_CAPS de esta conexión (0 = el agente no soporta memoria). */
    val caps: Int
    suspend fun histogram(): MemReply<List<HistoRow>>
    suspend fun instances(classSig: String, max: Int = MemoryLimits.INSTANCES): MemReply<List<HeapObj>>
    suspend fun open(handle: Long, from: Int = 0, max: Int = MemoryLimits.ARRAY_PAGE): MemReply<HeapObj>
    suspend fun statics(classSig: String): MemReply<HeapObj>
    suspend fun referrers(handle: Long): MemReply<List<HeapRef>>
    suspend fun findText(q: TextOptions, max: Int = MemoryLimits.TEXT_HITS): MemReply<List<TextHit>>
}

object MemoryLimits {
    const val INSTANCES = 200
    const val ARRAY_PAGE = 100
    const val TEXT_HITS = 100
    const val HISTO_PAGE = 100
    /** Clases que pide el histograma; si llegan tantas, puede haber más fuera. */
    const val HISTO_TOP = 4000
    const val TIMEOUT_MS = 60_000L
}

// ---------- Estados de pantalla ----------

sealed interface MemState<out T> {
    data object Idle : MemState<Nothing>
    data object Loading : MemState<Nothing>
    data object Empty : MemState<Nothing>
    data class Unsupported(val message: String) : MemState<Nothing>
    data class Failed(val message: String) : MemState<Nothing>
    data class Data<T>(val value: T, val notice: String? = null, val pauseNs: Long = 0) : MemState<T>
}

fun statusMessage(status: Int): String = when (status) {
    1 -> "El agente está ocupado con otro pedido; reintenta en un momento"
    2 -> "El agente no soporta esta consulta"
    3 -> "El objeto ya no está disponible (se liberó o la app se reconectó)"
    4 -> "El agente no pudo recorrer la memoria (error del sistema)"
    5 -> "Respuesta cortada por tamaño: se muestra solo lo recibido"
    6 -> "Pedido inválido"
    else -> "Error del agente (estado $status)"
}

const val GENERIC_ERROR = "No se pudo consultar la memoria; vuelve a intentarlo"
const val TIMEOUT_MESSAGE = "Tiempo agotado: la app no respondió a tiempo"

/** Aviso cuando falta el bit [bit] de AGENT_CAPS; null si está. */
fun unsupportedMessage(caps: Int, bit: Int): String? = when {
    caps and bit != 0 -> null
    caps == 0 -> "El agente no soporta memoria: vuelve a lanzar la app con el Inspector actualizado"
    else -> "El agente no soporta esta función"
}

/**
 * Ejecuta un pedido a la vez: [start] cancela el anterior. Emite Loading, luego Data/Empty/Failed.
 * Nunca traga la cancelación; el tiempo vencido es un estado, no una excepción.
 */
class MemLoader<T>(
    private val scope: CoroutineScope,
    private val timeoutMs: Long = MemoryLimits.TIMEOUT_MS,
    private val onState: (MemState<T>) -> Unit,
) {
    private var job: Job? = null
    private var seq = 0 // un resultado de un pedido reemplazado se descarta, sin depender del dispatcher

    fun start(isEmpty: (T) -> Boolean = { false }, call: suspend () -> MemReply<T>) {
        job?.cancel()
        val mine = ++seq
        onState(MemState.Loading)
        job = scope.launch {
            val st: MemState<T> = try {
                val r = withTimeout(timeoutMs) { call() }
                if (isEmpty(r.value)) MemState.Empty
                else MemState.Data(r.value, (r.value as? List<*>)?.let { trimmedNotice(it.size, r.total) }
                    ?: if (r.truncated) statusMessage(5) else null, r.pauseNs)
            } catch (e: TimeoutCancellationException) {
                MemState.Failed(TIMEOUT_MESSAGE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MemorySourceException) {
                MemState.Failed(if ((e.status == 5 || e.status == 6) && !e.message.isNullOrBlank()) e.message!! else statusMessage(e.status))
            } catch (e: Exception) {
                MemState.Failed(GENERIC_ERROR)
            }
            if (mine == seq) onState(st)
        }
    }

    fun cancel() { seq++; job?.cancel(); job = null; onState(MemState.Idle) }
}

// ---------- Formato ----------

/** "512 B", "1,2 KB", "34,5 MB" (coma decimal). */
internal fun formatBytes(n: Long): String {
    if (n < 0) return "-" + formatBytes(-n)
    if (n < 1024) return "$n B"
    var v = n.toDouble(); var i = -1
    val u = arrayOf("KB", "MB", "GB", "TB")
    while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
    return String.format(Locale.US, "%.1f", v).replace('.', ',') + " " + u[i]
}

internal fun pauseNotice(lastPauseNs: Long?): String {
    val base = "La app queda en pausa mientras se recorre la memoria"
    return if (lastPauseNs == null) base else "$base (la última vez: ${(lastPauseNs + 500_000) / 1_000_000} ms)"
}

private val PRIMS = mapOf(
    'I' to "int", 'J' to "long", 'Z' to "boolean", 'B' to "byte", 'C' to "char", 'S' to "short",
    'F' to "float", 'D' to "double", 'V' to "void",
)

/** Tipo corto y real: `Ljava/util/ArrayList;` → ArrayList, `[Ljava/lang/String;` → String[], `I` → int. */
internal fun typeName(sig: String, names: NameResolver): String {
    val dims = sig.takeWhile { it == '[' }.length
    val el = sig.drop(dims)
    val base = if (el.startsWith("L")) names.cls(el).substringAfterLast('.')
    else PRIMS[el.firstOrNull()] ?: el.substringAfterLast('.')
    return base + "[]".repeat(dims)
}

private fun valueText(v: WireValue, names: NameResolver): String = when (v) {
    WireValue.Unreadable -> "<ilegible>"
    is WireValue.Boxed -> valueText(v.value, names)
    else -> TextFormat.value(v) { names.cls(it) }
}

private fun arrType(a: WireValue.Arr, names: NameResolver) = typeName(a.classSig, names).removeSuffix("[]") + "[${a.length}]"

private fun line(name: String, type: String, v: WireValue, names: NameResolver, openable: Boolean, copied: Boolean = true): String {
    val tail = if (!copied) " (no copiado)" else if (openable) " → abrir" else ""
    return when (v) {
        is WireValue.Obj -> "$name: ${typeName(v.classSig, names)}$tail"
        is WireValue.Arr -> "$name: ${arrType(v, names)}$tail"
        else -> "$name: ${typeName(type, names)} = ${valueText(v, names)}"
    }
}

internal fun fieldLine(f: HeapField, names: NameResolver): String = line(f.name, f.type, f.value, names, openable = true)

internal fun copyFieldLine(f: CopyField, names: NameResolver): String =
    line(f.name, f.type, f.value, names, openable = f.child != null, copied = f.child != null || (f.value !is WireValue.Obj && f.value !is WireValue.Arr))

/** Estáticos: `size` trae el estado JVMTI de la clase; el bit 4 es INITIALIZED. */
internal fun staticsHeader(o: HeapObj, names: NameResolver = NameResolver.Raw): String =
    if (o.size and 4L == 0L) "Clase sin inicializar: sus estáticos todavía no tienen valor"
    else "Estáticos de " + names.cls(o.classSig).substringAfterLast('.')

internal fun excerpt(hit: TextHit): AnnotatedString = buildAnnotatedString {
    val pre = if (hit.cutBefore) "…" else ""
    append(pre); append(hit.text)
    if (hit.cutAfter) append("…")
    val s = (hit.start + pre.length).coerceIn(0, length)
    val e = (hit.end + pre.length).coerceIn(s, length)
    addStyle(SpanStyle(fontWeight = FontWeight.Bold, background = Color(0x66FFEB3B)), s, e)
}

internal fun captureSummary(c: CaptureEntry, names: NameResolver = NameResolver.Raw, zone: TimeZone = TimeZone.getDefault()): String {
    val time = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(c.tsMs))
    val kind = if (c.isReturn) "retorno" else "entrada"
    val root = c.copy.rootNode?.let { c.copy.nodes.getOrNull(it) }
    val body = if (root == null) valueText(c.copy.root, names) else {
        val shown = root.fields.take(2).joinToString(", ") { it.name + "=" + valueText(it.value, names) }
        typeName(root.classSig, names) + "{" + shown + (if (root.fields.size > 2 || c.copy.truncated) ", …}" else "}")
    }
    return buildString {
        append(time).append(" · ").append(kind).append(" · ").append(body)
        if (c.omitted > 0) append(" · ").append(c.omitted).append(if (c.omitted == 1L) " omitida" else " omitidas")
        if (c.trimmed > 0) append(" · ").append(c.trimmed).append(if (c.trimmed == 1L) " recortada" else " recortadas")
    }
}

/** Más grandes primero; "+1000 · +16 KB · nueva". */
internal fun growthRows(g: List<Growth>, names: NameResolver, limit: Int = 100): List<GrowthRow> =
    g.sortedWith(compareByDescending<Growth> { it.dBytes }.thenByDescending { it.dCount }).take(limit).map {
        val count = if (it.dCount >= 0) "+${it.dCount}" else "${it.dCount}"
        val bytes = formatBytes(it.dBytes).let { s -> if (it.dBytes >= 0) "+$s" else s }
        GrowthRow(it.classSig, names.cls(it.classSig), "$count · $bytes" + if (it.isNew) " · nueva" else "", it.isNew)
    }

// ---------- Navegación ----------

/** Pila de objetos abiertos; [path] = "Cache › entradas › [0]". */
internal class ObjectNav(private val names: NameResolver = NameResolver.Raw) {
    private val stack = ArrayList<Pair<HeapObj, String>>()
    val current: HeapObj? get() = stack.lastOrNull()?.first
    val path: List<String> get() = stack.map { it.second }
    val pathText: String get() = path.joinToString(" › ")

    /** [via] = nombre del campo por el que se llegó; el primero se rotula con la clase. */
    fun push(o: HeapObj, via: String? = null) {
        stack.add(o to (if (stack.isEmpty() || via == null) names.cls(o.classSig).substringAfterLast('.') else via))
    }

    /** Vuelve al anterior y lo devuelve; null (sin quitar nada) si ya es el primero. */
    fun back(): HeapObj? {
        if (stack.size <= 1) return null
        stack.removeAt(stack.lastIndex)
        return stack.last().first
    }
}

/** Navegación sobre una copia de captura; los ciclos son válidos (cada paso apila otro nodo). */
internal class CopyNav(private val copy: ObjCopy, private val names: NameResolver = NameResolver.Raw) {
    private val stack = ArrayList<Pair<Int, String>>()

    init { copy.rootNode?.takeIf { it in copy.nodes.indices }?.let { stack.add(it to label(it)) } }

    private fun label(i: Int) = names.cls(copy.nodes[i].classSig).substringAfterLast('.')
    val node: CopyNode? get() = stack.lastOrNull()?.let { copy.nodes[it.first] }
    val path: List<String> get() = stack.map { it.second }

    fun open(fieldIndex: Int): Boolean {
        val f = node?.fields?.getOrNull(fieldIndex) ?: return false
        val c = f.child?.takeIf { it in copy.nodes.indices } ?: return false
        stack.add(c to f.name)
        return true
    }

    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
}

// ---------- Listas acotadas ----------

data class Page(val from: Int, val to: Int, val total: Int) {
    val hasPrev get() = from > 0
    val hasNext get() = to < total
    val label get() = if (total == 0) "0" else "${from + 1}–$to de $total"
}

fun pageOf(total: Int, page: Int, size: Int = MemoryLimits.ARRAY_PAGE): Page {
    val sz = size.coerceAtLeast(1)
    val p = page.coerceIn(0, maxOf(0, (total - 1) / sz))
    return Page(p * sz, minOf(total, p * sz + sz), total)
}

data class HistoItem(val classSig: String, val name: String, val count: Long, val bytes: Long, val text: String)

/** Histograma con nombres reales y filtro por texto; más grandes primero (la vista lo pagina con [pageOf]). */
internal fun histoRows(rows: List<HistoRow>, names: NameResolver, query: String = "", limit: Int = MemoryLimits.HISTO_PAGE): List<HistoItem> {
    val q = query.trim()
    return rows.map { HistoItem(it.classSig, names.cls(it.classSig), it.count, it.bytes, "${it.count} · ${formatBytes(it.bytes)}") }
        .filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }
        .sortedByDescending { it.bytes }.take(limit)
}

/** "recortado: hay N" cuando el agente devolvió menos de las que existen; null si no. */
fun trimmedNotice(shown: Int, total: Long?): String? =
    if (total != null && total > shown) "recortado: hay $total" else null

/** Una línea por referente; tocar uno lo abre (si [HeapRef.handle] != 0). */
internal fun refLine(r: HeapRef, names: NameResolver): String {
    val kind = when (r.kind) {
        1 -> "Raíz JNI global"; 2 -> "Clase del sistema"; 3 -> "Hilo"; 4 -> "Local de pila"; 5 -> "Monitor"; 6 -> "Otra raíz"
        else -> null
    }
    val cls = names.cls(r.classSig).substringAfterLast('.')
    return when {
        kind == null -> cls + if (r.via.isNotEmpty()) "." + r.via else ""
        r.classSig.isEmpty() -> kind
        else -> "$kind · $cls"
    }
}

/** Capturas de la sesión: más nuevas primero y filtro opcional por método. */
internal fun capturesView(all: List<CaptureEntry>, methodKey: String? = null, limit: Int = 200): List<CaptureEntry> =
    all.filter { methodKey == null || it.methodKey == methodKey }.sortedByDescending { it.tsMs }.take(limit)

internal fun copyNotice(tsMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
    val t = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).apply { timeZone = zone }.format(Date(tsMs))
    return "Copia tomada a las $t; puede no ser atómica si otro hilo la cambiaba"
}

// ---------- Configuración de capturas ----------

/** Agrega [new] o reemplaza [old] al editar; la misma clave (clase+método+firma) es la misma captura y gana la nueva. */
internal fun upsertConfig(list: List<CaptureConfig>, old: CaptureConfig?, new: CaptureConfig): List<CaptureConfig> =
    list.filter { it.key != new.key && (old == null || it.key != old.key) } + new

/** Hora de pared (ms) de un `ts` monotónico del agente (CLOCK_MONOTONIC en ns, el mismo reloj que `System.nanoTime` del Inspector); null si no encaja con la sesión (otro arranque del dispositivo). */
internal fun wallClockOf(tsNs: Long, nowWallMs: Long, nowMonoNs: Long, startedAtMs: Long): Long? {
    val ageMs = (nowMonoNs - tsNs) / 1_000_000
    if (ageMs < -2000) return null  // del futuro de verdad: no es de este arranque
    // CLOCK_MONOTONIC no avanza en reposo profundo: la hora puede salir más tarde de la real por lo dormido desde la captura.
    val wall = nowWallMs - ageMs.coerceAtLeast(0)
    return if (wall >= startedAtMs - 1000) wall else null
}

/** "14:02:31 · retorno · Token{…} · 3 omitidas"; sin hora de pared, "#id" en su lugar. */
internal fun captureRowLine(r: CaptureRow, wallMs: Long?, zone: TimeZone = TimeZone.getDefault()): String {
    val head = if (wallMs != null) SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = zone }.format(Date(wallMs)) else "#${r.id}"
    val body = if (r.omitted > 0 && !r.summary.contains("omitida")) "${r.summary} · ${r.omitted} " + if (r.omitted == 1) "omitida" else "omitidas" else r.summary
    return "$head · $body"
}

/** Aviso de la vista de estáticos: varias clases con el mismo nombre (otro classloader) o respuesta cortada. */
internal fun staticsNotice(total: Long?, truncated: Boolean): String? = when {
    (total ?: 0) > 1 -> "Hay $total clases con ese nombre (otro classloader): se muestra la inicializada"
    truncated -> statusMessage(5)
    else -> null
}

/** "≈1000 · 16 KB" (≈ cuando el muestreo escala los conteos). */
internal fun allocCounts(count: Long, bytes: Long, scaled: Boolean) = (if (scaled) "≈" else "") + count + " · " + formatBytes(bytes)

internal fun reindexMessage(n: Int) = if (n == 1) "Reindexada 1 captura con los nombres de ahora" else "Reindexadas $n capturas con los nombres de ahora"

/** Descriptor de método con las clases reales (`(Lcom/x/Y;I)V` con los nombres de R8 traducidos). */
internal fun realDescriptor(sig: String, names: NameResolver): String =
    Regex("L([^;]+);").replace(sig) { m -> "L" + names.cls(m.value).replace('.', '/') + ";" }

/** Borrador de captura de un método de la traza (el [def] ya trae nombres reales si pasó por `names.def`). */
internal fun captureDraft(def: AgentMessage.MethodDef, names: NameResolver): CaptureConfig {
    val d = names.def(def)
    return CaptureConfig(realClass = names.cls(d.classSig), realMethod = d.name, realSig = realDescriptor(d.sig, names))
}

/** Estado y contadores en vivo de un gancho de captura: "instalada · omitidas 3 · recortadas 1 · guardadas 20". */
internal fun captureLiveText(c: CaptureLive?): String {
    val st = when (c?.state) {
        0 -> "instalada"
        1 -> "se armará al cargar su clase"
        2 -> "no disponible" + (c.note?.let { ": $it" } ?: "")
        3 -> "inválida"
        else -> "pendiente: aplica al relanzar o reconectar la app"
    }
    if (c == null) return st
    return buildList {
        add(st)
        if (c.omitted > 0) add("omitidas ${c.omitted}")
        if (c.trimmed > 0) add("recortadas ${c.trimmed}")
        if (c.stored > 0) add("guardadas ${c.stored}")
    }.joinToString(" · ")
}
