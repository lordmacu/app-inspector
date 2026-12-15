package com.lordmacu.inspector.query

import com.lordmacu.inspector.daemon.AgentOptions
import com.lordmacu.inspector.daemon.PackageGuard
import com.lordmacu.inspector.intervene.InterventionJson

sealed interface QueryRequest {
    data class Screen(val pkg: String) : QueryRequest
    data class Ui(val pkg: String) : QueryRequest
    data class Snapshot(val pkg: String) : QueryRequest
    data class Shot(val pkg: String, val id: Long) : QueryRequest
    /** Tras la línea siguen [bytes] bytes del mapping.txt. */
    data class MappingPut(val pkg: String, val version: String, val bytes: Long) : QueryRequest
    data class Launch(val pkg: String, val trace: Boolean, val traceMain: Boolean = false, val nativeTls: Boolean = false, val memCap: String = "", val late: Boolean = false, val procs: List<String> = emptyList(), val webviewDbg: Boolean = false) : QueryRequest
    /** Adopta el agente ya inyectado en [pid] (sin relanzar la app). */
    data class Reconnect(val pkg: String, val pid: Int) : QueryRequest
    /** [session] null = la viva (o la última guardada). */
    data class Exceptions(val pkg: String, val session: Long?) : QueryRequest
    data class Summary(val pkg: String, val session: Long?) : QueryRequest
    data class Sessions(val pkg: String) : QueryRequest
    data class MethodsLive(val pkg: String, val after: Long = 0, val limit: Int = 200) : QueryRequest
    data class TraceSet(val pkg: String, val on: Boolean?, val include: List<String> = emptyList(), val exclude: List<String> = emptyList()) : QueryRequest
    /** Contador de retención de escritura (I3): `maxMs`/`p99Ms`/`over15ms`/`count`. Proceso-global; [pkg] solo valida la línea. */
    data class AnalysisPerf(val pkg: String) : QueryRequest
    /** ¿De dónde salió [text] (ya decodificado)? [session] null = live. */
    data class FindValue(val pkg: String, val session: Long?, val text: String, val ignoreCase: Boolean) : QueryRequest
    /** Lista de toques y cambios de pantalla de la sesión. [session] null = live. */
    data class Taps(val pkg: String, val session: Long?) : QueryRequest
    /** Qué corrió tras el toque [index] (el de la lista `taps`). */
    data class Tap(val pkg: String, val session: Long?, val index: Int) : QueryRequest
    /** Toca el centro del bounds de un nodo (por [viewId] o [id] del árbol `ui`); [long] = toque mantenido. Necesita «Permitir intervenir». */
    data class UiTap(val pkg: String, val viewId: String?, val id: Int?, val long: Boolean = false) : QueryRequest
    /** Desliza: por nodo ([viewId]/[id] + [dir] + [frac]) o por coordenadas ([dir] null → usa from/to), en [durMs]. Necesita «Permitir intervenir». */
    data class UiSwipe(val pkg: String, val viewId: String?, val id: Int?, val dir: String?, val frac: Double,
                       val fromX: Int, val fromY: Int, val toX: Int, val toY: Int, val durMs: Int) : QueryRequest
    /** Escribe [text] en un campo (por [viewId] o el enfocado) y/o ejecuta [key] (back|home|recents|notifications|enter). Necesita «Permitir intervenir». */
    data class UiInput(val pkg: String, val viewId: String?, val text: String?, val key: String?) : QueryRequest
    /** Seguir un objeto: por [hash] (con signo) o por el primer retorno de [method] (`Clase.método`). [session] null = live. */
    data class Follow(val pkg: String, val session: Long?, val hash: Int?, val method: String?) : QueryRequest

    /** Tiempos por método y árbol de llamadas; [tid] limita a un hilo, [top] = métodos listados. */
    data class Profile(val pkg: String, val session: Long?, val tid: Int?, val top: Int, val appOnly: Boolean = false) : QueryRequest
    /** Tirones del hilo principal. */
    data class Jank(val pkg: String, val session: Long?) : QueryRequest

    // ---- Memoria (fase 5): nombres reales; los topes ya vienen recortados al rango admitido ----
    sealed interface MemoryQuery : QueryRequest
    data class HeapHisto(val pkg: String, val top: Int) : MemoryQuery
    data class Heap(val pkg: String, val cls: String, val max: Int, val sub: Boolean) : MemoryQuery
    /** Por [handle] o por [cls]+[hash] (hexadecimal en la línea, aquí con signo); [field] = índice a abrir, [from] = desde dónde (arreglos). */
    data class Object(val pkg: String, val handle: Long?, val cls: String?, val hash: Int?, val field: Int?, val from: Int) : MemoryQuery
    data class Referrers(val pkg: String, val handle: Long) : MemoryQuery
    /** `pin` ([on]) fija el [handle] para que el GC no lo recolecte; `unpin` lo suelta, con [handle] 0 = todos. */
    data class Pin(val pkg: String, val handle: Long, val on: Boolean) : MemoryQuery
    /** Lee el trozo [offset, offset+len) de un handle (String/byte[]/char[]/arreglo primitivo); [enc] = cómo rendirlo (text|hex|base64, null = por tipo). */
    data class ReadHandle(val pkg: String, val handle: Long, val offset: Long, val len: Int, val enc: String?) : MemoryQuery
    /** Módulos nativos cargados. */
    data class Modules(val pkg: String, val pid: Int? = null, val procs: Boolean = false, val regions: Boolean = false, val all: Boolean = false, val from: Long = 0, val to: Long = 0) : MemoryQuery
    /** [spec] = `0xADDR` o `módulo+0xOFF`; [len] en 1..65536; [b64] = respuesta solo `{address,length,b64}`. */
    data class NativeRead(val pkg: String, val spec: String, val len: Int, val b64: Boolean = false, val pid: Int? = null) : MemoryQuery
    /** HW breakpoint agentless en [addr] (absoluta) de [pid]: [type] x|w|rw, [count] 1..64, [timeoutMs] 1..30000, [len] 1|2|4|8. */
    data class NativeHwbp(val pkg: String, val pid: Int, val addr: Long, val type: String, val count: Int, val timeoutMs: Int, val len: Int,
                          val derefSpec: String? = null, val ret: Boolean = false, val watch: Boolean = false, val follow: Boolean = false, val stop: Boolean = false,
                          val filterSpec: String? = null, val chainSpec: String? = null, val stack: Int = 0) : MemoryQuery
    /** Consulta ([stop] = false) o detiene ([stop] = true) un hwbp persistente por su [token]. */
    data class NativeHwbpPoll(val pkg: String, val token: String, val stop: Boolean = false) : MemoryQuery
    /** Reanuda (SIGCONT) un proceso congelado por un hwbp-watch con --stop. */
    data class NativeHwbpResume(val pkg: String, val pid: Int) : MemoryQuery
    /** Captura de red: [host] = IP a.b.c.d o null; [iface] = interfaz o any. */
    data class Pcap(val pkg: String, val iface: String, val port: Int, val host: String?, val seconds: Int, val max: Int) : MemoryQuery
    data class Pdump(val pkg: String, val pid: Int, val addr: Long, val len: Long) : MemoryQuery
    /** Busca dex en memoria: [all] incluye lo file-backed del sistema/apk; [from]/[to] acotan (to 0 = sin límite); [max] 1..64. */
    data class DexScan(val pkg: String, val all: Boolean, val from: Long, val to: Long, val max: Int) : MemoryQuery
    /** Bytes (representación DEX) de UNA clase viva; [classSig] = firma JNI `Lcom/foo/Bar;`. Responde {handle,total}. */
    data class ClassDump(val pkg: String, val classSig: String, val listing: Boolean = false) : MemoryQuery
    /** [hex] = patrón en dígitos hex minúsculas (1..256 bytes); [module] = nombre de archivo o null (todo el proceso); [max] 1..200. */
    data class NativeFind(val pkg: String, val hex: String, val module: String?, val max: Int, val from: Long = 0, val to: Long = 0, val after: Long = 0, val pid: Int? = null) : MemoryQuery
    /** Enumera clases cargadas: exactamente uno de [implements] (nombre de interfaz), [assignableTo] (clase o interfaz), [declares] (nombre de método exacto), [annotated] (tipo de anotación o *, exige inApp) o [returns] (retorno JNI, p. ej. "[B"). [inApp] limita al classloader de la app; [from] pagina; [max] 1..500. */
    data class Classes(val pkg: String, val implements: String?, val returns: String?, val inApp: Boolean, val from: Int, val max: Int, val assignableTo: String? = null, val declares: String? = null, val annotated: String? = null, val all: Boolean = false, val nameContains: String? = null) : MemoryQuery
    /** Gancho nativo arbitrario: [loc] = patrón hex, `0xADDR` o `+0xOFF`; [dump] = `x0:32,...` (vacío = x0..x7). Requiere allow intervene. */
    data class NativeHookSet(val pkg: String, val module: String, val loc: String, val maxHits: Int, val dump: String, val hw: Boolean = false, val all: Boolean = false) : MemoryQuery
    /** [id] = ranura 0..7, o -1 = todos. */
    data class NativeHookClear(val pkg: String, val id: Int) : MemoryQuery
    data class NativeHookList(val pkg: String) : MemoryQuery
    data class Alloc(val pkg: String, val seconds: Int, val every: Int) : MemoryQuery
    data class Statics(val pkg: String, val cls: String, val field: Int?) : MemoryQuery
    /** [pattern] ya decodificado (texto, o dígitos hex si [hex]); [where] = bits 1 String, 2 char[], 4 byte[]. */
    data class HeapText(val pkg: String, val pattern: String, val ignoreCase: Boolean, val hex: Boolean, val where: Int, val max: Int, val after: Int = 0) : MemoryQuery
    data class Capture(
        val pkg: String, val cls: String, val method: String, val sig: String?, val depth: Int,
        val copyThis: Boolean, val copyArgs: Boolean, val copyRet: Boolean, val rate: Int?, val off: Boolean,
        val stack: Boolean = true,
    ) : MemoryQuery
    /** Vacía todas las capturas guardadas (también las de predicado); los ganchos vivos siguen hasta relanzar. */
    data class CaptureClear(val pkg: String) : MemoryQuery
    /** Captura por predicado: métodos de clases de la app que devuelven [returns] (descriptor JNI) o se llaman [declares] (uno solo). Sin [arm] solo lista (dry-run). */
    data class CapturePredicate(val pkg: String, val returns: String?, val inApp: Boolean, val arm: Boolean, val from: Int, val max: Int, val declares: String? = null, val stack: Boolean = true) : MemoryQuery
    /** Sin [text]: ascendente desde [after]; con [text]: más nuevas primero, página siguiente con [before]. */
    data class Captures(val pkg: String, val session: Long?, val method: String?, val text: String?, val limit: Int, val after: Long, val before: Long = Long.MAX_VALUE) : MemoryQuery
    data class CaptureOps(val pkg: String, val session: Long?, val methods: List<String>, val after: Long, val limit: Int, val bytes: Boolean) : MemoryQuery
    data class CaptureGet(val pkg: String, val id: Long, val session: Long?) : MemoryQuery

    // ---- API para la PC (fase 9): nombres reales; los topes ya vienen recortados ----
    sealed interface ApiQuery : QueryRequest
    /** [session] null = la viva; [include] = clases/métodos (cualquiera); [sinceMs] = solo lo de los últimos n ms de la sesión. */
    data class Trace(val pkg: String, val session: Long?, val after: Long, val limit: Int, val sinceMs: Long?, val include: List<String>, val match: String? = null, val matchRe: Boolean = false) : ApiQuery
    data class Events(val pkg: String, val session: Long?, val category: String?, val after: Long, val limit: Int) : ApiQuery
    data class Net(val pkg: String, val session: Long?, val url: String?, val limit: Int) : ApiQuery
    data class NetGet(val pkg: String, val session: Long?, val id: Long, val maxBody: Int) : ApiQuery
    /** Fija ([on]) o suelta una petición por id para que no se evicte y `net-get` la dé sin recortar. */
    data class NetPin(val pkg: String, val session: Long?, val id: Long, val on: Boolean) : ApiQuery
    /** Regla de captura por patrón de URL: `list`, `add` (pattern) o `clear` (pattern null = todas). */
    data class NetCaptureRule(val pkg: String, val op: String, val pattern: String? = null) : ApiQuery
    data class Get(val pkg: String, val target: String) : ApiQuery
    data class Methods(val pkg: String, val cls: String, val inherited: Boolean) : ApiQuery
    /** [args] = el arreglo JSON sin interpretar; [timeoutMs] ya en 1000..60000. */
    data class Call(val pkg: String, val target: String, val args: String, val on: String?, val onMain: Boolean, val timeoutMs: Int, val sig: String?, val newInst: Boolean = false, val pin: Boolean = false, val observe: Boolean = false, val construct: Boolean = false) : ApiQuery

    object Apps : QueryRequest
    data class AllowCall(val pkg: String, val on: Boolean) : QueryRequest
    data class SetEnabled(val pkg: String, val on: Boolean) : QueryRequest

    // ---- Intervenir (fase 7): textos ya decodificados (%XX); los ids de punto/regla van en 1..65535 (65472+ = bp pre-armados) ----
    sealed interface IvQuery : QueryRequest
    /**
     * [op]: set | list | clear | resume | frame | set-local | force-return | wait. [method] = `Clase.método`. En clear [id] es el punto (-1 = todos, `clear all`); hold renueva el plazo del parkId; en resume/frame/set-local/force-return
     * es el parkId (-1 = todos); [mode] de resume: 0 seguir, 1 into, 2 over, 3 out. [timeoutS] = tope de la pausa (set) o de la espera (wait). force-return devuelve el marco 0 con [value].
     */
    data class Bp(
        val pkg: String, val op: String, val method: String = "", val sig: String? = null, val line: Int = -1, val once: Boolean = false,
        val main: Boolean = false, val timeoutS: Int = 0, val cond: String = "", val id: Int = 0, val mode: Int = 0, val depth: Int = 0,
        val slot: Int = 0, val value: com.lordmacu.inspector.wire.InputValue? = null,
        val action: com.lordmacu.inspector.intervene.BpAction? = null,
    ) : IvQuery
    /** [op]: return | arg | list | clear. [argIndex] solo en arg. */
    data class Rule(
        val pkg: String, val op: String, val method: String = "", val sig: String? = null, val argIndex: Int = 0,
        val value: com.lordmacu.inspector.wire.InputValue? = null, val cond: String = "", val once: Boolean = false, val id: Int = 0,
    ) : IvQuery
    /** [op]: add | list | clear. [method] "" = cualquiera. El cuerpo: [body] en la línea, o [bodyLen] bytes tras ella. */
    data class NetRule(
        val pkg: String, val op: String, val method: String = "", val pattern: String = "", val status: Int = 200,
        val headers: List<String> = emptyList(), val body: String? = null, val bodyLen: Long = 0, val once: Boolean = false, val id: Int = 0,
    ) : IvQuery
    /** [op]: status | undo-all | log | allow. */
    data class Iv(val pkg: String, val op: String, val session: Long? = null, val after: Long = 0, val limit: Int = 200, val on: Boolean = false) : IvQuery

    /** Estado en vivo: valor actual, historial, búsqueda y alta/baja de vigilancias. */
    sealed interface StateQuery : QueryRequest
    data class State(val pkg: String, val session: Long?) : StateQuery
    data class StateList(val pkg: String) : StateQuery
    data class StateAdd(val pkg: String, val target: String, val initial: Boolean, val sig: String = "", val full: Boolean = false) : StateQuery
    /** Sirve el valor completo guardado de un evento de estado ([seq]) por trozos (limit <= 16384). */
    data class StateValue(val pkg: String, val session: Long?, val seq: Long, val offset: Int, val limit: Int) : StateQuery
    data class StateAddNative(val pkg: String, val spec: String, val len: Int, val hw: Boolean, val periodMs: Int) : StateQuery
    data class StateFrameworks(val pkg: String, val on: Boolean) : StateQuery
    data class StateRemove(val pkg: String, val target: String) : StateQuery
    data class StateHistory(val pkg: String, val session: Long?, val id: String, val obj: Long?, val after: Long, val limit: Int) : StateQuery
    data class StateFromView(val pkg: String, val cls: String?, val watch: Boolean) : StateQuery
    data class StateSearch(val pkg: String, val session: Long?, val text: String, val ignoreCase: Boolean, val limit: Int, val after: Long = 0) : StateQuery

    /** Lista los shared_prefs/ de [pkg], o con [name] su contenido parseado. Solo lectura. */
    data class Prefs(val pkg: String, val name: String?) : QueryRequest
    /** Bytes de [path] (dentro del data dir de [pkg]) desde [offset], hasta [len] (1..65536); [enc] text|hex|base64. Solo lectura. */
    data class ReadFile(val pkg: String, val path: String, val offset: Long, val len: Int, val enc: String) : QueryRequest
    data class Sqlite(val pkg: String, val db: String, val query: String, val max: Int) : QueryRequest

    /** Línea bien formada pero con un argumento inválido que merece su propio mensaje (`err <message>`). */
    data class Invalid(val message: String) : QueryRequest
}

/** Una línea de texto por pedido; respuesta `ok <n>\n` + n bytes de JSON, o `err <motivo>\n`. Nunca se ejecuta nada. */
object QueryProtocol {
    const val MAX_MAPPING_BYTES = 200L shl 20
    const val MAX_LINE = 4096  // los comandos de la fase 3 siguen limitados a 512 en parse()
    internal const val MAX_LINE_LEGACY = 512
    /** Tope de --since-ms: el handler lo pasa a ns (x 1_000_000) y 1e12 ms x 1e6 aún cabe en Long. */
    internal const val MAX_SINCE_MS = 1_000_000_000_000L
    // la versión viaja codificada con %XX (un versionName puede llevar espacios o '+'); aquí se decodifica
    private val VERSION_TOKEN = Regex("^[A-Za-z0-9._+%-]{1,200}$")

    // <> permitidos para hookear constructores (Clase.<init>) y <clinit>; el agente (isMethodName) valida que el
    // nombre de método sea exactamente <init>/<clinit> o un identificador, así que un <> suelto se rechaza aguas abajo.
    private val METHOD_TOKEN = Regex("^[A-Za-z0-9_.$<>]{1,200}$")

    private fun decodeVersion(t: String): String? {
        if (!VERSION_TOKEN.matches(t)) return null
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < t.length) {
            if (t[i] == '%') {
                val h = t.substring(i + 1, minOf(i + 3, t.length))
                // exactamente dos dígitos hexadecimales: toIntOrNull(16) aceptaría "-1" o "+1"
                if (h.length != 2 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val b = h.toInt(16)
                out.write(b); i += 3
            } else { out.write(t[i].code); i++ }
        }
        val v = out.toString(Charsets.UTF_8)
        return v.takeIf { it.length in 1..64 && it.none { c -> c < ' ' || c.code == 127 } }
    }

    private val CLASS_RAW = Regex("^[A-Za-z0-9_.$%-]{1,300}$")
    // nombre ya decodificado: `com.x.Y`, `[I`, `[Ljava/lang/String;`, `[[Lcom.x.Y;`
    private val CLASS_NAME = Regex("^\\[{0,255}[A-Za-z0-9_.$;/]{1,200}$")
    // El módulo acepta nombre de archivo (libcrypto.so) o una ruta parcial con `/` (conscrypt/lib64/libcrypto.so): el agente
    // casa por basename si no trae `/`, o por sufijo de la ruta completa si lo trae (moduleMatches), estable entre arranques.
    private val NATIVE_MODULE = Regex("^[A-Za-z0-9_.+/-]{1,128}$")
    private val METHOD_NAME = Regex("^[A-Za-z0-9_$]{1,128}$")
    private val JNI_RET = Regex("^\\[*([BCDFIJSZ]|L[^;\\s]+;)$")
    private val CLASS_SIG = Regex("^L[A-Za-z0-9_$/.\\-]{1,300};$")
    private val ADDR_HEX = Regex("^0x[0-9a-fA-F]{1,16}$")
    private val NATIVE_SPEC = Regex("^(0x[0-9a-fA-F]{1,16}|[A-Za-z0-9_.+/-]{1,128}[+]0x[0-9a-fA-F]{1,16})$")
    private val HASH_HEX = Regex("^[0-9a-fA-F]{1,8}$")
    private val MODULE_NAME = Regex("^[A-Za-z0-9_.+/-]{1,128}$")
    // loc del gancho nativo: patrón hex (par, 1..64 bytes), dirección absoluta 0xADDR, u offset +0xOFF (hex implícito ok).
    // ...o un símbolo exportado (sym:NOMBRE, o NOMBRE si no es hex: SHA256_Init); el agente decide patrón o símbolo
    private val HOOK_LOC = Regex("^(insn:[a-z][a-z0-9]{0,31}|0x[0-9a-fA-F]{1,16}|[+]0x[0-9a-fA-F]{1,16}|[+][0-9a-fA-F]{1,16}|[0-9a-fA-F]{2,128}|(sym:)?[A-Za-z_][A-Za-z0-9_.]{0,254})$")
    // x0..x30 | sp | pc; el agente aplica el tope real (x0..x30/sp/pc en inline y con --hw).
    private val DUMP_REG = "(x([0-9]|[12][0-9]|30)|sp|pc)"
    private val DUMP_OFF = "[+](0[xX][0-9a-fA-F]{1,16}|[0-9]{1,19})"
    // REG, REG:bytes o REG[+OFF][(->|=>)+OFF...]:bytes (offset base opcional; 0..4 saltos; -> lee 8 B, => lee 4 B; :bytes obligatorio y > 0 con base o flechas); los topes finos (8192...) los valida el agente.
    private val DUMP_ITEM = "($DUMP_REG(:[0-9]{1,4})?|$DUMP_REG($DUMP_OFF)?((->|=>)$DUMP_OFF){1,4}:[1-9][0-9]{0,3}|$DUMP_REG$DUMP_OFF:[1-9][0-9]{0,3}|ret)"
    internal val DUMP_SPEC = Regex("^$DUMP_ITEM(,$DUMP_ITEM)*$")

    /** Clase en la línea: tal cual, o con %XX (ctl.ps1 codifica `[` y `;`, que el sh interno no puede ver); solo ASCII imprimible. */
    internal fun decodeClass(t: String): String? {
        if (!CLASS_RAW.matches(t)) return null
        val out = StringBuilder()
        var i = 0
        while (i < t.length) {
            if (t[i] == '%') {
                val h = t.substring(i + 1, minOf(i + 3, t.length))
                if (h.length != 2 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val b = h.toInt(16)
                if (b !in 0x21..0x7e) return null
                out.append(b.toChar()); i += 3
            } else { out.append(t[i]); i++ }
        }
        return out.toString().takeIf { CLASS_NAME.matches(it) }
    }
    // texto libre (patrón de heap-text, --sig, --text): siempre %XX; ctl.ps1 lo codifica y InspectorCtl lo pasa tal cual
    // intervenir: lo que deja pasar tools/ctl.ps1 (patrones de URL llevan / : = , @), siempre con %XX para el resto
    private val IV_TOKEN = Regex("^[A-Za-z0-9._+%:/=,@$-]{1,300}$")
    private val SQL_QUERY = Regex("^[A-Za-z0-9._+%:/=,@$-]{1,3200}$")  // query SQL %XX; cabe en MAX_LINE (4096)
    private val TEXT_TOKEN = Regex("^[A-Za-z0-9._+%-]{1,300}$")
    // ui-input --text: hasta 300 caracteres de cualquier tipo; uno de 4 bytes viaja como 12 (%XX x4) y cabe en MAX_LINE
    private val UI_TEXT_TOKEN = Regex("^[A-Za-z0-9._+%:/=,@$-]{1,3600}$")
    private const val UI_TEXT_MAX = 300

    /** Texto UTF-8 con %XX (patrón de `heap-text`, `--sig`, `--text`); null si es inválido, vacío, con controles o de más de 128 caracteres. */
    internal fun decodeText(t: String): String? = decodeTextRaw(t)?.takeIf { it.length <= MAX_TEXT }

    private const val MAX_TEXT = 128
    private const val TOO_LONG = "Texto demasiado largo (máx. 128)"

    /** Igual que [decodeText] pero sin el tope de largo (para poder explicarlo). */
    private fun decodeTextRaw(t: String, wide: Boolean = false, token: Regex = if (wide) IV_TOKEN else TEXT_TOKEN): String? {
        if (!token.matches(t)) return null
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < t.length) {
            if (t[i] == '%') {
                val h = t.substring(i + 1, minOf(i + 3, t.length))
                if (h.length != 2 || !h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                out.write(h.toInt(16)); i += 3
            } else { out.write(t[i].code); i++ }
        }
        val v = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { return null }
        return v.takeIf { it.isNotEmpty() && it.none { c -> c < ' ' || c.code == 127 } }
    }

    /** Opciones `--x [valor]` desde [from]; null si hay una desconocida, repetida o sin valor. */
    private fun opts(t: List<String>, from: Int, valued: Set<String>, flags: Set<String>): Map<String, String?>? {
        val m = HashMap<String, String?>()
        var i = from
        while (i < t.size) {
            val k = t[i]
            when {
                k in flags && k !in m -> { m[k] = null; i++ }
                k in valued && k !in m && i + 1 < t.size -> { m[k] = t[i + 1]; i += 2 }
                else -> return null
            }
        }
        return m
    }

    /** Entero >= 0 recortado a [lo]..[hi]; [def] si falta; null si no es número. */
    private fun num(s: String?, def: Int, lo: Int, hi: Int): Int? =
        if (s == null) def else s.toIntOrNull()?.takeIf { it >= 0 }?.coerceIn(lo, hi)

    /** (válido, id): sin valor o `live` = (true, null). */
    private fun sessionOf(s: String?): Pair<Boolean, Long?> {
        if (s == null || s == "live") return true to null
        val id = s.toLongOrNull()?.takeIf { it > 0 }
        return (id != null) to id
    }

    // spec = reg:off:len, con chase opcional @off2:len2 (en reg+off hay un puntero; lee len2 bytes desde *ptr+off2)
    private val DEREF_1 = "(?:x(?:[0-9]|[12][0-9]|30)|sp|pc):-?(?:0x)?[0-9a-fA-F]{1,8}:(?:[1-9]|[1-9][0-9]|1[0-9]{2}|2[0-4][0-9]|25[0-6])(?:@-?(?:0x)?[0-9a-fA-F]{1,8}:(?:[1-9]|[1-9][0-9]|1[0-9]{2}|2[0-4][0-9]|25[0-6]))?"
    private val DEREF_SPEC = Regex("(?:$DEREF_1)(?:,(?:$DEREF_1)){0,15}")
    private val HWBP_FILTER_SPEC = Regex("[a-zA-Z0-9:,]{1,256}")
    private val HWBP_CHAIN_SPEC = Regex("[a-zA-Z0-9:_-]{1,128}")
    private val HWBP_TOKEN get() = com.lordmacu.inspector.daemon.InspectorDaemon.HWBP_TOKEN

    private fun pidOf(o: Map<String, String?>): Int? = o["--pid"]?.takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..4194304 }

    private fun isHex(s: String) = s.isNotEmpty() && s.length % 2 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun whereBits(w: String?): Int? {
        if (w == null) return 7
        val parts = w.split(',')
        if (parts.any { it != "s" && it != "c" && it != "b" }) return null
        return parts.distinct().sumOf { if (it == "s") 1 else if (it == "c") 2 else 4 }
    }

    private fun parseMemory(cmd: String, pkg: String, p: List<String>): QueryRequest? = when (cmd) {
        "modules" -> opts(p, 2, setOf("--pid", "--from", "--to"), setOf("--procs", "--regions", "--all"))?.let { o ->
            val pid = pidOf(o)
            val addrs = listOf("--from", "--to").map { k -> o[k]?.let { v -> if (ADDR_HEX.matches(v)) v.substring(2).toULong(16) else null } ?: if (k in o) null else 0uL }
            val from = addrs[0]; val to = addrs[1]
            val reg = "--regions" in o
            when {
                "--procs" in o && "--pid" in o -> QueryRequest.Invalid("--procs y --pid son excluyentes")
                reg && "--procs" in o -> QueryRequest.Invalid("--regions y --procs son excluyentes")
                reg && "--pid" !in o -> QueryRequest.Invalid("--regions exige --pid")
                // shortcut: --all/--from/--to fuera de --regions se rechazan (no se ignoran en silencio)
                !reg && ("--all" in o || "--from" in o || "--to" in o) -> QueryRequest.Invalid("--all/--from/--to solo valen con --regions")
                "--pid" in o && pid == null -> null
                from == null || to == null -> null
                "--to" in o && (to == 0uL || to <= from) -> null
                else -> QueryRequest.Modules(pkg, pid, "--procs" in o, reg, "--all" in o, from.toLong(), to.toLong())
            }
        }
        "native-read" -> if (p.size >= 4 && NATIVE_SPEC.matches(p[2])) opts(p, 4, setOf("--pid"), setOf("--b64"))?.let { o ->
            val pid = pidOf(o)
            if ("--pid" in o && pid == null) null else p[3].toIntOrNull()?.takeIf { it in 1..65536 }?.let { QueryRequest.NativeRead(pkg, p[2], it, "--b64" in o, pid) }
        } else null
        // native-hwbp[-watch] <pkg> <0xADDR> [--type x|w|rw] [--count n] [--timeout ms] [--len n] [--deref reg:off:len,…] [--ret] --pid N
        "native-hwbp", "native-hwbp-watch" -> if (p.size < 3 || !ADDR_HEX.matches(p[2])) null else opts(p, 3, setOf("--pid", "--type", "--count", "--timeout", "--len", "--deref", "--filter", "--chain", "--stack"), setOf("--ret", "--follow-threads", "--stop"))?.let { o ->
            val pid = pidOf(o); val watch = cmd == "native-hwbp-watch"
            // sin recorte: num() coerce-a, aquí un valor fuera de rango es un error
            fun rng(k: String, def: Int, r: IntRange): Int? = (o[k]?.toIntOrNull() ?: if (k in o) null else def)?.takeIf { it in r }
            val type = o["--type"] ?: "x"; val count = rng("--count", 1, 1..64); val tmo = rng("--timeout", 5000, 1..(if (watch) 600000 else 30000)); val len = rng("--len", 4, 1..8)
            val deref = o["--deref"]
            when {
                "--pid" !in o -> QueryRequest.Invalid("$cmd exige --pid")
                pid == null || type !in listOf("x", "w", "rw") || count == null || tmo == null || len == null || len !in listOf(1, 2, 4, 8) -> null
                deref != null && !DEREF_SPEC.matches(deref) -> null
                o["--filter"]?.let { !HWBP_FILTER_SPEC.matches(it) } == true -> null
                o["--chain"]?.let { !HWBP_CHAIN_SPEC.matches(it) } == true -> null
                else -> QueryRequest.NativeHwbp(pkg, pid, p[2].substring(2).toULong(16).toLong(), type, count, tmo, len, deref, "--ret" in o, watch, "--follow-threads" in o, "--stop" in o, o["--filter"], o["--chain"], o["--stack"]?.toIntOrNull()?.coerceIn(0, 64) ?: 0)
            }
        }
        // native-hwbp-poll|native-hwbp-stop <pkg> --token t
        "native-hwbp-poll", "native-hwbp-stop" -> opts(p, 2, setOf("--token"), emptySet())?.let { o ->
            o["--token"]?.takeIf { HWBP_TOKEN.matches(it) }?.let { QueryRequest.NativeHwbpPoll(pkg, it, cmd.endsWith("stop")) }
        }
        // native-hwbp-resume <pkg> --pid N  (SIGCONT a un proceso congelado por --stop)
        "native-hwbp-resume" -> opts(p, 2, setOf("--pid"), emptySet())?.let { o ->
            val pid = pidOf(o)
            if ("--pid" !in o) QueryRequest.Invalid("$cmd exige --pid") else pid?.let { QueryRequest.NativeHwbpResume(pkg, it) }
        }
        // pcap <pkg> --port n [--host a.b.c.d] [--iface i] [--seconds s] [--max n]
        "pcap" -> opts(p, 2, setOf("--port", "--host", "--iface", "--seconds", "--max"), emptySet())?.let { o ->
            fun rng(k: String, def: Int, r: IntRange): Int? = (o[k]?.toIntOrNull() ?: if (k in o) null else def)?.takeIf { it in r }
            val port = rng("--port", 0, 1..65535); val sec = rng("--seconds", 20, 1..120); val max = rng("--max", 2000, 1..4000)
            val iface = o["--iface"] ?: "any"; val host = o["--host"]
            when {
                "--port" !in o -> QueryRequest.Invalid("pcap exige --port")
                port == null || sec == null || max == null || !Regex("[A-Za-z0-9_.-]{1,16}").matches(iface) || (host != null && !Regex("(\\d{1,3}[.]){3}\\d{1,3}").matches(host)) -> null
                else -> QueryRequest.Pcap(pkg, iface, port, host, sec, max)
            }
        }
        // pdump <pkg> <0xADDR> <len bytes: dec o 0xhex, 1..512MiB> --pid N  (vuelca una región a archivo y la baja; para emulación offline)
        "pdump" -> if (p.size < 4 || !ADDR_HEX.matches(p[2])) null else opts(p, 4, setOf("--pid"), emptySet())?.let { o ->
            val pid = pidOf(o)
            val len = p[3].let { if (ADDR_HEX.matches(it)) it.substring(2).toULongOrNull(16) else it.toULongOrNull() }?.toLong()
            when {
                "--pid" !in o -> QueryRequest.Invalid("pdump exige --pid")
                pid == null || len == null || len < 1L || len > (512L shl 20) -> null
                else -> QueryRequest.Pdump(pkg, pid, p[2].substring(2).toULong(16).toLong(), len)
            }
        }
        // dex-scan <pkg> [--all] [--from 0xA] [--to 0xB] [--max n]
        "dex-scan" -> opts(p, 2, setOf("--from", "--to", "--max"), setOf("--all"))?.let { o ->
            val max = num(o["--max"], 64, 1, 64)
            val addrs = listOf("--from", "--to").map { k -> o[k]?.let { v -> if (ADDR_HEX.matches(v)) v.substring(2).toULong(16).toLong() else null } ?: if (k in o) null else 0L }
            val from = addrs[0]; val to = addrs[1]
            if (max == null || from == null || to == null || ("--to" in o && (to == 0L || to.toULong() <= from.toULong())) || (o["--max"]?.toIntOrNull()?.let { it !in 1..64 } == true)) null
            else QueryRequest.DexScan(pkg, "--all" in o, from, to, max)
        }
        // native-find <pkg> <patrón> [--text] [--module <lib>] [--max n] [--from 0xA] [--to 0xB] [--after 0xC]: patrón = hex (0x.. o aabbcc) o, con --text, texto %XX
        "native-find" -> if (p.size < 3) QueryRequest.Invalid("Escribe qué buscar") else opts(p, 3, setOf("--module", "--max", "--from", "--to", "--after", "--pid"), setOf("--text"))?.let { o ->
            val max = num(o["--max"], 100, 1, 200)
            val addrs = listOf("--from", "--to", "--after").map { k -> o[k]?.let { v -> if (ADDR_HEX.matches(v)) v.substring(2).toULong(16) else null } ?: if (k in o) null else 0uL }
            val from = addrs[0] ?: 0uL; val to = addrs[1] ?: 0uL; val after = addrs[2] ?: 0uL
            val toBad = "--to" in o && (to == 0uL || to <= maxOf(from, after))  // --to 0 explícito = "sin tope" en el agente: se rechaza
            val mod = o["--module"]
            val hex = if ("--text" in o) decodeText(p[2])?.toByteArray(Charsets.UTF_8)?.joinToString("") { "%02x".format(it) }
                else com.lordmacu.inspector.memory.NativeMem.parseHex(p[2])?.joinToString("") { "%02x".format(it) }
            when {
                max == null || addrs.any { it == null } || ("--pid" in o && pidOf(o) == null) || toBad || (mod != null && !NATIVE_MODULE.matches(mod)) -> null
                hex == null || hex.length > 512 -> QueryRequest.Invalid("Patrón inválido: hex en pares de dígitos (1..256 bytes) o --text con texto %XX")
                else -> QueryRequest.NativeFind(pkg, hex, mod, max, from.toLong(), to.toLong(), after.toLong(), pidOf(o))
            }
        }
        // class-dump <pkg> <firma JNI Lcom/foo/Bar;>
        // class-dump <pkg> <firma JNI> [--format dex|listing]
        "class-dump" -> if (p.size < 3) null else opts(p, 3, setOf("--format"), emptySet())?.let { o ->
            val fmt = o["--format"] ?: "dex"
            when {
                !CLASS_SIG.matches(p[2]) -> QueryRequest.Invalid("class-dump: la clase va como firma JNI, p. ej. Lcom/foo/Bar;")
                fmt != "dex" && fmt != "listing" -> QueryRequest.Invalid("class-dump: --format es dex o listing")
                else -> QueryRequest.ClassDump(pkg, p[2], fmt == "listing")
            }
        }
        // classes <pkg> (--implements <interfaz> | --returns <retorno JNI, p. ej. [B>) [--in-app] [--from n] [--max n]
        "classes" -> opts(p, 2, setOf("--implements", "--returns", "--assignable-to", "--declares", "--annotated", "--name-contains", "--from", "--max"), setOf("--in-app", "--all"))?.let { o ->
            val impl = o["--implements"]; val ret = o["--returns"]; val asg = o["--assignable-to"]; val dec = o["--declares"]; val ann = o["--annotated"]; val nc = o["--name-contains"]
            val all = "--all" in o
            val from = num(o["--from"], 0, 0, 1_000_000)
            val max = num(o["--max"], 200, 1, 500)
            when {
                from == null || max == null -> null
                listOfNotNull(impl, ret, asg, dec, ann, nc).size + (if (all) 1 else 0) != 1 -> QueryRequest.Invalid("Da exactamente uno: --implements <interfaz>, --assignable-to <clase o interfaz>, --declares <método>, --annotated <tipo de anotación o *> (con --in-app), --name-contains <subcadena del nombre>, --returns <retorno JNI, p. ej. [B> o --all (vuelca todas las clases de la app)")
                dec != null && !METHOD_NAME.matches(dec) -> QueryRequest.Invalid("--declares es un nombre de método exacto (letras, dígitos, _ y $; sin '.', ';' ni <init>)")
                else -> QueryRequest.Classes(pkg, impl, ret, all || "--in-app" in o, from, max, asg, dec, ann, all, nc)  // --all fuerza inApp (sin acotar, volcaría el framework)
            }
        }
        "methods-live" -> opts(p, 2, setOf("--after", "--limit"), emptySet())?.let { o ->
            val after = num(o["--after"], 0, 0, Int.MAX_VALUE)  // cursor rowid (cabe en Int: ninguna sesión tiene 2e9 métodos)
            val limit = num(o["--limit"], 200, 1, 500)
            if (after == null || limit == null) null else QueryRequest.MethodsLive(pkg, after.toLong(), limit)
        }
        "trace-set" -> opts(p, 2, setOf("--include", "--exclude"), setOf("--on", "--off"))?.let { o ->
            val on = if ("--on" in o) true else if ("--off" in o) false else null
            val include = o["--include"]?.split(',')?.filter { it.isNotBlank() }?.take(32) ?: emptyList()
            val exclude = o["--exclude"]?.split(',')?.filter { it.isNotBlank() }?.take(32) ?: emptyList()
            when {
                "--on" in o && "--off" in o -> QueryRequest.Invalid("--on y --off no van juntos")
                on == null && include.isEmpty() && exclude.isEmpty() -> QueryRequest.Invalid("trace-set necesita al menos --on/--off, o --include/--exclude <prefijos separados por coma>")
                else -> QueryRequest.TraceSet(pkg, on, include, exclude)
            }
        }
        "heap-histo" -> opts(p, 2, setOf("--top"), emptySet())?.let { o -> num(o["--top"], 100, 1, 5000)?.let { QueryRequest.HeapHisto(pkg, it) } }
        "heap" -> (if (p.size < 3) null else decodeClass(p[2]))?.let { cls ->
            opts(p, 3, setOf("--max"), setOf("--sub"))?.let { o -> num(o["--max"], 200, 1, 1000)?.let { QueryRequest.Heap(pkg, cls, it, "--sub" in o) } }
        }
        "object" -> if (p.size < 3) null else opts(p, 3, setOf("--field", "--from"), emptySet())?.let { o ->
            val f = o["--field"]?.toIntOrNull()?.takeIf { it >= 0 }
            val from = num(o["--from"], 0, 0, Int.MAX_VALUE)
            if ((o["--field"] != null && f == null) || from == null) null
            else p[2].substringBeforeLast('@', "").takeIf { '@' in p[2] }?.let { c ->
                val h = p[2].substringAfterLast('@')
                val cls = decodeClass(c)
                if (cls == null || !HASH_HEX.matches(h)) null else QueryRequest.Object(pkg, null, cls, h.toLong(16).toInt(), f, from)
            } ?: p[2].takeIf { '@' !in it }?.toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Object(pkg, it, null, null, f, from) }
        }
        "referrers" -> if (p.size == 3) p[2].toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Referrers(pkg, it) } else null
        "pin" -> if (p.size == 3) p[2].toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Pin(pkg, it, true) } else null
        "unpin" -> if (p.size == 3) (if (p[2] == "all") 0L else p[2].toLongOrNull()?.takeIf { it > 0 })?.let { QueryRequest.Pin(pkg, it, false) } else null
        // read <pkg> <handle> [--offset n] [--len n] [--enc text|hex|base64]: trozo de un handle, len 1..16384
        "read" -> if (p.size < 3) null else p[2].toLongOrNull()?.takeIf { it > 0 }?.let { h ->
            opts(p, 3, setOf("--offset", "--len", "--enc"), emptySet())?.let { o ->
                val offset = if (o["--offset"] == null) 0L else o["--offset"]!!.toLongOrNull()?.takeIf { it in 0..0xFFFFFFFFL }
                val len = num(o["--len"], 4096, 1, 16384)
                val enc = o["--enc"]
                if (offset == null || len == null || (enc != null && enc !in setOf("text", "hex", "base64"))) null
                else QueryRequest.ReadHandle(pkg, h, offset, len, enc)
            }
        }
        "alloc" -> if (p.size < 3) null else p[2].toIntOrNull()?.takeIf { it >= 1 }?.let { sec ->
            opts(p, 3, setOf("--every"), emptySet())?.let { o -> num(o["--every"], 64, 1, 65536)?.let { QueryRequest.Alloc(pkg, minOf(sec, 60), it) } }
        }
        "statics" -> (if (p.size < 3) null else decodeClass(p[2]))?.let { cls -> opts(p, 3, setOf("--field"), emptySet())?.let { o ->
            val f = o["--field"]?.toIntOrNull()?.takeIf { it >= 0 }
            if (o["--field"] != null && f == null) null else QueryRequest.Statics(pkg, cls, f)
        } }
        "heap-text" -> if (p.size < 3) QueryRequest.Invalid("Escribe qué buscar") else opts(p, 3, setOf("--in", "--max", "--after"), setOf("--ci", "--hex"))?.let { o ->
            val pat = decodeTextRaw(p[2])
            val after = num(o["--after"], 0, 0, Int.MAX_VALUE)
            val where = whereBits(o["--in"])
            val max = num(o["--max"], 100, 1, 500)
            when {
                pat == null || where == null || max == null || after == null -> null
                pat.length > MAX_TEXT -> QueryRequest.Invalid(TOO_LONG)
                "--hex" in o && !isHex(pat.filterNot { it.isWhitespace() }) ->
                    QueryRequest.Invalid("Hex inválido: usa pares de dígitos (0-9, a-f), por ejemplo 6a7b")
                else -> QueryRequest.HeapText(pkg, pat, "--ci" in o, "--hex" in o, where, max, after)
            }
        }
        "capture" -> if (p.getOrNull(2) == "--clear") (if (p.size == 3) QueryRequest.CaptureClear(pkg) else QueryRequest.Invalid("--clear va solo: capture <pkg> --clear"))
        else if (p.getOrNull(2)?.startsWith("--") == true) opts(p, 2, setOf("--returns", "--declares", "--from", "--max"), setOf("--in-app", "--arm", "--no-stack"))?.let { o ->
                val from = num(o["--from"], 0, 0, 1_000_000)
                val max = num(o["--max"], 500, 1, 500)
                when {
                    from == null || max == null -> null
                    o["--returns"]?.let { !JNI_RET.matches(it) } == true -> QueryRequest.Invalid("--returns debe ser un descriptor JNI (p. ej. [B, Ljava/lang/String;)")
                    o["--returns"] != null && o["--declares"] != null -> QueryRequest.Invalid("Da solo uno: --returns o --declares")
                    o["--declares"]?.let { !METHOD_NAME.matches(it) } == true -> QueryRequest.Invalid("--declares es un nombre de método exacto (letras, dígitos, _ y $; sin '.', ';' ni <init>)")
                    o["--returns"] == null && o["--declares"] == null -> QueryRequest.Invalid("Da --returns <retorno JNI, p. ej. [B> o --declares <método>, con --in-app")
                    "--in-app" !in o -> QueryRequest.Invalid("--returns/--declares exigen --in-app (sin acotar a la app, el resultado es inmanejable)")
                    else -> QueryRequest.CapturePredicate(pkg, o["--returns"], true, "--arm" in o, from, max, o["--declares"], "--no-stack" !in o)
                }
            }
        else if (p.size < 3 || !METHOD_TOKEN.matches(p[2]) || !p[2].contains('.')) null
            else opts(p, 3, setOf("--sig", "--depth", "--rate"), setOf("--no-this", "--no-args", "--no-ret", "--off", "--no-stack"))?.let { o ->
                val sig = o["--sig"]?.let { decodeText(it) }
                val depth = num(o["--depth"], 3, 1, 8)
                val rate = o["--rate"]?.let { num(it, 20, 1, 1000) }
                if ((o["--sig"] != null && sig == null) || depth == null || (o["--rate"] != null && rate == null)) null
                else QueryRequest.Capture(pkg, p[2].substringBeforeLast('.'), p[2].substringAfterLast('.'), sig, depth,
                    "--no-this" !in o, "--no-args" !in o, "--no-ret" !in o, rate, "--off" in o, "--no-stack" !in o)
            }
        "captures" -> opts(p, 2, setOf("--session", "--method", "--text", "--limit", "--after", "--before"), emptySet())?.let { o ->
            val (ok, sid) = sessionOf(o["--session"])
            val method = o["--method"]?.takeIf { METHOD_TOKEN.matches(it) }
            val text = o["--text"]?.let { decodeText(it) }
            val limit = num(o["--limit"], 50, 1, 200)
            val before = if (o["--before"] == null) Long.MAX_VALUE else o["--before"]!!.toLongOrNull()?.takeIf { it > 0 }
            val after = if (o["--after"] == null) 0L else o["--after"]!!.toLongOrNull()?.takeIf { it >= 0 }
            if (o["--before"] != null && o["--text"] == null) QueryRequest.Invalid("--before solo se usa con --text (más nuevas primero); sin texto pagina con --after")
            else if (o["--after"] != null && o["--text"] != null) QueryRequest.Invalid("--after no se combina con --text; con texto pagina con --before")
            else if (!ok || (o["--method"] != null && method == null) || (o["--text"] != null && text == null) || limit == null || after == null || before == null) null
            else QueryRequest.Captures(pkg, sid, method, text, limit, after, before)
        }
        "capture-ops" -> opts(p, 2, setOf("--session", "--method", "--after", "--limit"), setOf("--bytes"))?.let { o ->
            val (ok, sid) = sessionOf(o["--session"])
            val methods = o["--method"]?.split(',')?.filter { it.isNotEmpty() }.orEmpty()
            val limit = num(o["--limit"], 20, 1, 50)
            val after = if (o["--after"] == null) 0L else o["--after"]!!.toLongOrNull()?.takeIf { it >= 0 }
            if (!ok || limit == null || after == null || (o["--method"] != null && (methods.isEmpty() || methods.size > 8 || !methods.all { METHOD_TOKEN.matches(it) }))) null
            else QueryRequest.CaptureOps(pkg, sid, methods, after, limit, "--bytes" in o)
        }
        "capture-get" -> if (p.size < 3) null else p[2].toLongOrNull()?.takeIf { it > 0 }?.let { id ->
            opts(p, 3, setOf("--session"), emptySet())?.let { o -> sessionOf(o["--session"]).let { (ok, sid) -> if (ok) QueryRequest.CaptureGet(pkg, id, sid) else null } }
        }
        else -> null
    }

    private val ON_REF = Regex("^(#[0-9]{1,18}|[A-Za-z0-9_.$\\[;/]{1,300}@[0-9a-fA-F]{1,8})$")
    private val TARGET_TOKEN = Regex("^[#A-Za-z0-9_.$@]{1,500}$")
    private val CATEGORY_TOKEN = Regex("^[A-Za-z0-9_.-]{1,40}$")
    // viewId de recurso: `pkg:id/nombre`, `android:id/...` o solo el sufijo `nombre`.
    private val VIEWID_TOKEN = Regex("^[A-Za-z0-9_.:/-]{1,200}$")
    private val UI_KEYS = setOf("back", "home", "recents", "notifications", "enter")

    private fun parseUiTap(pkg: String, p: List<String>): QueryRequest? = opts(p, 2, setOf("--view", "--id"), setOf("--long"))?.let { o ->
        val view = o["--view"]?.takeIf { VIEWID_TOKEN.matches(it) }
        val id = o["--id"]?.toIntOrNull()?.takeIf { it >= 0 }
        when {
            (o["--view"] != null && view == null) || (o["--id"] != null && id == null) -> null
            (view == null) == (id == null) -> QueryRequest.Invalid("ui-tap: indica --view <viewId> o --id <n> (exactamente uno)")
            else -> QueryRequest.UiTap(pkg, view, id, "--long" in o)
        }
    }

    private val SWIPE_DIRS = setOf("up", "down", "left", "right")

    /** "x,y" -> (x, y) con ambos >= 0; null si no cuadra. */
    private fun xy(s: String?): Pair<Int, Int>? {
        val p = s?.split(',') ?: return null
        if (p.size != 2) return null
        val x = p[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val y = p[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return x to y
    }

    private fun parseUiSwipe(pkg: String, p: List<String>): QueryRequest? {
        val o = opts(p, 2, setOf("--view", "--id", "--dir", "--frac", "--from", "--to", "--dur"), emptySet()) ?: return null
        val dur = num(o["--dur"], 300, 50, 5000) ?: return null
        val byCoords = o["--from"] != null || o["--to"] != null
        val byNode = o["--dir"] != null || o["--view"] != null || o["--id"] != null || o["--frac"] != null
        if (byCoords && byNode) return QueryRequest.Invalid("ui-swipe: usa --dir (por nodo) o --from/--to (por coordenadas), no ambos")
        if (byCoords) {
            val from = xy(o["--from"]); val to = xy(o["--to"])
            return if (from == null || to == null) QueryRequest.Invalid("ui-swipe por coordenadas: indica --from x,y y --to x,y")
            else QueryRequest.UiSwipe(pkg, null, null, null, 0.0, from.first, from.second, to.first, to.second, dur)
        }
        val view = o["--view"]?.takeIf { VIEWID_TOKEN.matches(it) }
        val id = o["--id"]?.toIntOrNull()?.takeIf { it >= 0 }
        val dir = o["--dir"]?.takeIf { it in SWIPE_DIRS }
        val frac = if (o["--frac"] == null) 0.6 else (o["--frac"]!!.toDoubleOrNull()?.takeIf { it in 0.05..1.0 } ?: return null)
        return when {
            (o["--view"] != null && view == null) || (o["--id"] != null && id == null) || (o["--dir"] != null && dir == null) -> null
            dir == null -> QueryRequest.Invalid("ui-swipe por nodo: indica --dir up|down|left|right (o usa --from/--to por coordenadas)")
            (view == null) == (id == null) -> QueryRequest.Invalid("ui-swipe por nodo: indica --view <viewId> o --id <n> (exactamente uno)")
            else -> QueryRequest.UiSwipe(pkg, view, id, dir, frac, 0, 0, 0, 0, dur)
        }
    }

    private fun parseUiInput(pkg: String, p: List<String>): QueryRequest? = opts(p, 2, setOf("--view", "--text", "--key"), emptySet())?.let { o ->
        val view = o["--view"]?.takeIf { VIEWID_TOKEN.matches(it) }
        val text = o["--text"]?.let { decodeTextRaw(it, token = UI_TEXT_TOKEN) }?.takeIf { it.codePointCount(0, it.length) <= UI_TEXT_MAX }
        val key = o["--key"]?.takeIf { it in UI_KEYS }
        when {
            (o["--view"] != null && view == null) || (o["--text"] != null && text == null) || (o["--key"] != null && key == null) -> null
            text == null && key == null -> QueryRequest.Invalid("ui-input: indica --text <%XX> y/o --key back|home|recents|notifications|enter")
            else -> QueryRequest.UiInput(pkg, view, text, key)
        }
    }

    private fun noControl(s: String) = s.isNotEmpty() && s.none { it < ' ' || it.code == 127 }

    private fun parseApi(cmd: String, pkg: String, p: List<String>): QueryRequest? = when (cmd) {
        "trace" -> if (p.size < 3) null else {
            val (ok, sid) = sessionOf(p[2])
            var after = 0L; var limit = 200; var since: Long? = null
            val include = ArrayList<String>()
            var match: String? = null; var matchRe = false
            var good = ok && (p[2] == "live" || sid != null)
            var seen = HashSet<String>()
            var i = 3
            while (good && i < p.size) {
                val k = p[i]; val v = p.getOrNull(i + 1)
                if (v == null) { good = false; break }
                when {
                    k == "--include" -> if (METHOD_TOKEN.matches(v) && include.size < 8) include += v else good = false
                    !seen.add(k) -> good = false
                    k == "--match" || k == "--match-re" -> decodeText(v)?.let { match = it; matchRe = k == "--match-re" } ?: run { good = false }
                    k == "--after" -> v.toLongOrNull()?.takeIf { it >= 0 }?.let { after = it } ?: run { good = false }
                    k == "--limit" -> num(v, 200, 1, 2000)?.let { limit = it } ?: run { good = false }
                    k == "--since-ms" -> v.toLongOrNull()?.takeIf { it >= 0 }?.let { since = minOf(it, MAX_SINCE_MS) } ?: run { good = false }
                    else -> good = false
                }
                i += 2
            }
            if ("--match" in seen && "--match-re" in seen) QueryRequest.Invalid("--match y --match-re no se combinan")
            else if (good) QueryRequest.Trace(pkg, sid, after, limit, since, include, match, matchRe) else null
        }
        "events" -> if (p.size < 3) null else {
            val (ok, sid) = sessionOf(p[2])
            opts(p, 3, setOf("--category", "--after", "--limit"), emptySet())?.let { o ->
                val after = if (o["--after"] == null) 0L else o["--after"]!!.toLongOrNull()?.takeIf { it >= 0 }
                val limit = num(o["--limit"], 200, 1, 2000)
                val cat = o["--category"]?.takeIf { CATEGORY_TOKEN.matches(it) }
                if (!ok || after == null || limit == null || (o["--category"] != null && cat == null)) null
                else QueryRequest.Events(pkg, sid, cat, after, limit)
            }
        }
        "net" -> if (p.size < 3) null else {
            val (ok, sid) = sessionOf(p[2])
            opts(p, 3, setOf("--url", "--limit"), emptySet())?.let { o ->
                val limit = num(o["--limit"], 100, 1, 500)
                val url = o["--url"]?.takeIf { it.length <= 300 && noControl(it) }
                if (!ok || limit == null || (o["--url"] != null && url == null)) null else QueryRequest.Net(pkg, sid, url, limit)
            }
        }
        "net-get" -> if (p.size < 4) null else {
            val (ok, sid) = sessionOf(p[2])
            val id = p[3].toLongOrNull()?.takeIf { it > 0 }
            opts(p, 4, setOf("--max-body"), emptySet())?.let { o ->
                val max = num(o["--max-body"], 8 * 1024, 1, 65536)
                if (!ok || id == null || max == null) null else QueryRequest.NetGet(pkg, sid, id, max)
            }
        }
        "net-pin" -> if (p.size < 4) null else {
            val (ok, sid) = sessionOf(p[2])
            val id = p[3].toLongOrNull()?.takeIf { it > 0 }
            opts(p, 4, emptySet(), setOf("--off"))?.let { o ->
                if (!ok || id == null) null else QueryRequest.NetPin(pkg, sid, id, "--off" !in o)
            }
        }
        "net-capture-rule" -> when (p.getOrNull(2)) {
            "list" -> if (p.size == 3) QueryRequest.NetCaptureRule(pkg, "list") else null
            "clear" -> when (p.size) {
                3 -> QueryRequest.NetCaptureRule(pkg, "clear")
                4 -> decodeTextRaw(p[3], true)?.takeIf { it.length <= 300 && noControl(it) }?.let { QueryRequest.NetCaptureRule(pkg, "clear", it) }
                else -> null
            }
            null -> null
            else -> if (p.size == 3) decodeTextRaw(p[2], true)?.takeIf { it.isNotBlank() && it.length <= 300 && noControl(it) }
                ?.let { QueryRequest.NetCaptureRule(pkg, "add", it) } else null
        }
        "get" -> if (p.size == 3 && TARGET_TOKEN.matches(p[2])) QueryRequest.Get(pkg, p[2]) else null
        "methods" -> (if (p.size < 3) null else decodeClass(p[2]))?.let { cls ->
            opts(p, 3, emptySet(), setOf("--inherited"))?.let { o -> QueryRequest.Methods(pkg, cls, "--inherited" in o) }
        }
        "call" -> if (p.size < 3 || !METHOD_TOKEN.matches(p[2]) || !p[2].contains('.')) null else {
            val hasArgs = p.size > 3 && !p[3].startsWith("--")
            val args = if (hasArgs) p[3] else "[]"
            opts(p, if (hasArgs) 4 else 3, setOf("--on", "--timeout", "--sig"), setOf("--on-main", "--on-new", "--pin", "--observe", "--construct"))?.let { o ->
                val on = o["--on"]?.takeIf { ON_REF.matches(it) }
                val secs = if (o["--timeout"] == null) 5 else o["--timeout"]!!.toIntOrNull()?.takeIf { it in 1..60 }
                val sig = o["--sig"]?.takeIf { it.length <= 600 && noControl(it) }
                val newInst = "--on-new" in o
                if (!args.startsWith("[") || args.length > 3500 || (o["--on"] != null && on == null) || secs == null || (o["--sig"] != null && sig == null)) null
                else QueryRequest.Call(pkg, p[2], args, on, "--on-main" in o, secs * 1000, sig, newInst, "--pin" in o, "--observe" in o, "--construct" in o)
            }
        }
        else -> null
    }

    private const val MAX_NET_BODY = 1L shl 20

    private fun ivId(s: String?) = s?.toIntOrNull()?.takeIf { it in 1..65535 }

    /** parkId o `all` (-1). */
    private fun parkRef(s: String?) = if (s == "all") -1 else s?.toIntOrNull()?.takeIf { it > 0 }

    /** `<valor>` con %XX decodificado y leído; si no vale, `err` con el motivo. */
    private fun withValue(t: String?, f: (com.lordmacu.inspector.wire.InputValue) -> QueryRequest?): QueryRequest? {
        val txt = t?.let { decodeTextRaw(it, true) } ?: return QueryRequest.Invalid("Valor inválido: escríbelo con %XX (por ejemplo %22hola%22)")
        val v = try { InterventionJson.parseValue(txt) } catch (e: IllegalArgumentException) { return QueryRequest.Invalid(e.message ?: "Valor inválido") }
        return f(v)
    }

    /** Acción automática de `bp set` (G3): `set-local:<slot>:<valor>` o `force-return:<valor>`, con el valor en %XX. null = inválida. */
    private fun parseBpAction(s: String): com.lordmacu.inspector.intervene.BpAction? {
        fun value(t: String) = decodeTextRaw(t, true)?.let { runCatching { InterventionJson.parseValue(it) }.getOrNull() }
        return when {
            s.startsWith("force-return:") -> value(s.removePrefix("force-return:"))?.let { com.lordmacu.inspector.intervene.BpAction.ForceReturn(it) }
            s.startsWith("set-local:") -> {
                val rest = s.removePrefix("set-local:")
                val i = rest.indexOf(':')
                if (i <= 0) return null
                val slot = rest.substring(0, i).toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
                value(rest.substring(i + 1))?.let { com.lordmacu.inspector.intervene.BpAction.SetLocal(0, slot, it) }
            }
            else -> null
        }
    }

    private fun parseBp(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "set" -> if (p.size < 4 || !METHOD_TOKEN.matches(p[3]) || '.' !in p[3]) null
            else opts(p, 4, setOf("--sig", "--line", "--timeout", "--if", "--action"), setOf("--once", "--main"))?.let { o ->
                val sig = o["--sig"]?.let { decodeTextRaw(it, true) }
                val cond = o["--if"]?.let { decodeTextRaw(it, true) }
                val line = if (o["--line"] == null) -1 else o["--line"]!!.toIntOrNull()?.takeIf { it >= 1 }
                val to = num(o["--timeout"], 0, 0, 600)
                val action = o["--action"]?.let { parseBpAction(it) }
                if ((o["--sig"] != null && sig == null) || (o["--if"] != null && cond == null) || line == null || to == null ||
                    (o["--action"] != null && action == null)) null
                else QueryRequest.Bp(pkg, "set", p[3], sig, line, "--once" in o, "--main" in o, to, cond ?: "", action = action)
            }
        "list" -> if (p.size == 3) QueryRequest.Bp(pkg, "list") else null
        "clear" -> if (p.size == 4) (if (p[3] == "all") -1 else ivId(p[3]))?.let { QueryRequest.Bp(pkg, "clear", id = it) } else null
        "hold" -> if (p.size == 4) parkRef(p[3])?.let { QueryRequest.Bp(pkg, "hold", id = it) } else null
        "resume" -> if (p.size in 4..5) parkRef(p[3])?.let { ref ->
            val mode = when (p.getOrNull(4)) { null -> 0; "into" -> 1; "over" -> 2; "out" -> 3; else -> -1 }
            if (mode < 0) null else QueryRequest.Bp(pkg, "resume", id = ref, mode = mode)
        } else null
        "frame" -> if (p.size == 5) parkRef(p[3])?.takeIf { it > 0 }?.let { ref -> p[4].toIntOrNull()?.takeIf { it in 0..255 }?.let { QueryRequest.Bp(pkg, "frame", id = ref, depth = it) } } else null
        "set-local" -> if (p.size == 7) parkRef(p[3])?.takeIf { it > 0 }?.let { ref ->
            val d = p[4].toIntOrNull()?.takeIf { it in 0..255 }; val slot = p[5].toIntOrNull()?.takeIf { it in 0..65535 }
            if (p[5].toIntOrNull() != null && slot == null) QueryRequest.Invalid("El slot debe estar entre 0 y 65535")
            else if (d == null || slot == null) null else withValue(p[6]) { QueryRequest.Bp(pkg, "set-local", id = ref, depth = d, slot = slot, value = it) }
        } else null
        "force-return" -> if (p.size == 5) parkRef(p[3])?.takeIf { it > 0 }?.let { ref -> withValue(p[4]) { QueryRequest.Bp(pkg, "force-return", id = ref, value = it) } } else null
        "wait" -> opts(p, 3, setOf("--timeout"), emptySet())?.let { o -> num(o["--timeout"], 60, 1, 60)?.let { QueryRequest.Bp(pkg, "wait", timeoutS = it) } }
        else -> null
    }

    private fun parseRule(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "return", "arg" -> {
            val arg = p[2] == "arg"
            val at = if (arg) 5 else 4  // [3]=método; arg: [4]=n; después el valor
            if (p.size <= at || !METHOD_TOKEN.matches(p[3]) || '.' !in p[3]) null
            else opts(p, at + 1, setOf("--sig", "--if"), setOf("--once"))?.let { o ->
                val sig = o["--sig"]?.let { decodeTextRaw(it, true) }
                val cond = o["--if"]?.let { decodeTextRaw(it, true) }
                val n = if (arg) p[4].toIntOrNull()?.takeIf { it in 0..254 } else 0
                if ((o["--sig"] != null && sig == null) || (o["--if"] != null && cond == null) || n == null) null
                else withValue(p[at]) { QueryRequest.Rule(pkg, p[2], p[3], sig, n, it, cond ?: "", "--once" in o) }
            }
        }
        "list" -> if (p.size == 3) QueryRequest.Rule(pkg, "list") else null
        "clear" -> if (p.size == 4) ivId(p[3])?.let { QueryRequest.Rule(pkg, "clear", id = it) } else null
        else -> null
    }

    private fun parseNetRule(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "list" -> if (p.size == 3) QueryRequest.NetRule(pkg, "list") else null
        "clear" -> if (p.size == 4) ivId(p[3])?.let { QueryRequest.NetRule(pkg, "clear", id = it) } else null
        null -> null
        else -> if (p.size < 4) null else {
            // Método HTTP (o `*`, que viaja como %2A) y patrón; las cabeceras se repiten, así que se leen a mano.
            val method = if (p[2] == "*" || p[2] == "%2A") "" else p[2].takeIf { it.length <= 16 && it.all { c -> c in 'A'..'Z' } }
            val pattern = decodeTextRaw(p[3], true)
            var status = 200; var body: String? = null; var bodyLen = 0L; var once = false; var bad = method == null || pattern == null
            val headers = ArrayList<String>()
            var i = 4
            while (!bad && i < p.size) {
                val v = p.getOrNull(i + 1)
                when {
                    p[i] == "--once" -> { once = true; i++ }
                    p[i] == "--status" && v != null -> { status = v.toIntOrNull()?.takeIf { it in 100..599 } ?: 0; if (status == 0) bad = true; i += 2 }
                    p[i] == "--header" && v != null -> { val h = decodeTextRaw(v, true); if (h == null || ": " !in h) bad = true else headers += h; i += 2 }
                    p[i] == "--body" && v != null && body == null && bodyLen == 0L -> { body = decodeTextRaw(v, true); if (body == null) bad = true; i += 2 }
                    p[i] == "--body-len" && v != null && body == null && bodyLen == 0L -> { bodyLen = v.toLongOrNull()?.takeIf { it in 1..MAX_NET_BODY } ?: 0L; if (bodyLen == 0L) bad = true; i += 2 }
                    else -> bad = true
                }
            }
            if (bad) null else QueryRequest.NetRule(pkg, "add", method!!, pattern!!, status, headers, body, bodyLen, once)
        }
    }

    private fun parseNativeHook(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "list" -> if (p.size == 3) QueryRequest.NativeHookList(pkg) else null
        "clear" -> if (p.size == 4) (if (p[3] == "all") -1 else p[3].toIntOrNull()?.takeIf { it in 0..7 })?.let { QueryRequest.NativeHookClear(pkg, it) } else null
        "set" -> if (p.size < 5 || !MODULE_NAME.matches(p[3]) || !HOOK_LOC.matches(p[4])) null
            else opts(p, 5, setOf("--dump", "--max-hits"), setOf("--hw", "--all"))?.let { o ->
                val dump = o["--dump"]
                val maxHits = num(o["--max-hits"], 1, 1, 65535)
                if ((dump != null && !DUMP_SPEC.matches(dump)) || maxHits == null) null
                else QueryRequest.NativeHookSet(pkg, p[3], p[4], maxHits, dump ?: "", "--hw" in o, "--all" in o)
            }
        else -> null
    }

    private fun parseIv(pkg: String, p: List<String>): QueryRequest? = when (p.getOrNull(2)) {
        "status", "undo-all" -> if (p.size == 3) QueryRequest.Iv(pkg, p[2]) else null
        "allow" -> if (p.size == 4 && (p[3] == "on" || p[3] == "off")) QueryRequest.Iv(pkg, "allow", on = p[3] == "on") else null
        "log" -> opts(p, 3, setOf("--session", "--after", "--limit"), emptySet())?.let { o ->
            val (ok, sid) = sessionOf(o["--session"])
            val after = if (o["--after"] == null) 0L else o["--after"]!!.toLongOrNull()?.takeIf { it >= 0 }
            val limit = num(o["--limit"], 200, 1, 1000)
            if (!ok || after == null || limit == null) null else QueryRequest.Iv(pkg, "log", sid, after, limit)
        }
        else -> null
    }

    /**
     * Sin comillas = `split(' ')` exacto. Con `"…"` al inicio de un token admite `\"` y `\\` (igual que `quoteArg` del CLI);
     * null si falta el cierre o algo pega con la comilla de cierre.
     */
    fun tokenize(line: String): List<String>? {
        val s = line.trim()
        if ('"' !in s) return s.split(' ')
        val out = ArrayList<String>()
        var i = 0
        while (i <= s.length) {
            val tok = StringBuilder()
            if (i < s.length && s[i] == '"') {
                i++
                while (i < s.length && s[i] != '"') {
                    if (s[i] == '\\') { if (s.getOrNull(i + 1).let { it != '"' && it != '\\' }) return null; i++ }  // solo \" y \\
                    tok.append(s[i]); i++
                }
                if (i >= s.length) return null
                i++
                if (i < s.length && s[i] != ' ') return null
            } else {
                while (i < s.length && s[i] != ' ') tok.append(s[i++])
            }
            out += tok.toString(); i++
        }
        return out
    }

    /** Comandos con tope de línea de [MAX_LINE]; los demás siguen en [MAX_LINE_LEGACY] (el servidor corta sin responder). */
    internal val NEW_COMMANDS = setOf("apps", "allow-call", "enable", "trace", "events", "net", "net-get", "net-pin", "net-capture-rule", "get", "methods", "call", "state", "state-history", "state-search", "state-value", "prefs", "read-file", "sqlite", "ui-input")

    private val STATE_ID = Regex("^[A-Za-z0-9._$%+@-]{1,300}$")  // `@` para los ids de retorno (Clase.método@return)

    /** Id de vigilancia (`Clase.campo` o `Clase.*`): `$` tal cual, el resto con %XX (UTF-8); sin controles. */
    internal fun decodeStateId(t: String): String? = if (STATE_ID.matches(t)) decodeTextRaw(t, true) else null

    private fun parseState(pkg: String, p: List<String>): QueryRequest? {
        val sess = p.getOrNull(2)
        return when (p[0]) {
            "state" -> when {
                p.size == 3 && sess == "list" -> QueryRequest.StateList(pkg)
                p.size == 3 && sessionOf(sess).first -> QueryRequest.State(pkg, sessionOf(sess).second)
                sess == "watch" && p.size in 4..6 -> decodeStateId(p[3])?.let { id ->
                    // Retorno de un método: watch Clase.método@return [--sig firma]. Campo: watch Clase.campo [--initial] [--full].
                    if (id.endsWith("@return")) opts(p, 4, setOf("--sig"), emptySet())?.let { o ->
                        val sig = if ("--sig" in o) (o["--sig"]?.let { decodeTextRaw(it, true) } ?: return@let null) else ""
                        QueryRequest.StateAdd(pkg, id, false, sig)
                    } else {
                        val flags = p.drop(4)
                        if (flags.any { it != "--initial" && it != "--full" } || flags.distinct().size != flags.size) null
                        else QueryRequest.StateAdd(pkg, id, "--initial" in flags, full = "--full" in flags)
                    }
                }
                sess == "watch-native" && p.size in 5..7 && NATIVE_SPEC.matches(p[3]) -> p[4].toIntOrNull()?.takeIf { it in 1..4096 }?.let { len ->
                    when {
                        p.size == 5 -> QueryRequest.StateAddNative(pkg, p[3], len, false, 100)
                        p.size == 6 && p[5] == "--hw" -> QueryRequest.StateAddNative(pkg, p[3], len, true, 0)
                        p.size == 7 && p[5] == "--poll" -> p[6].toIntOrNull()?.takeIf { it >= 20 }?.let { QueryRequest.StateAddNative(pkg, p[3], len, false, it) }
                        else -> null
                    }
                }
                sess == "from-view" && p.size in 3..6 -> opts(p, 3, setOf("--class"), setOf("--watch"))?.let { o ->
                    val c = o["--class"]?.let { decodeStateId(it) ?: return null }
                    QueryRequest.StateFromView(pkg, c, "--watch" in o)
                }
                p.size == 4 && sess == "unwatch" -> decodeStateId(p[3])?.let { QueryRequest.StateRemove(pkg, it) }
                p.size == 4 && sess == "frameworks" -> when (p[3]) { "on" -> QueryRequest.StateFrameworks(pkg, true); "off" -> QueryRequest.StateFrameworks(pkg, false); else -> null }
                else -> null
            }
            "state-value" -> if (p.size < 4 || !sessionOf(sess).first) null else p[3].toLongOrNull()?.takeIf { it > 0 }?.let { seq ->
                opts(p, 4, setOf("--offset", "--limit"), emptySet())?.let { o ->
                    val offset = if (o["--offset"] == null) 0 else o["--offset"]!!.toIntOrNull()?.takeIf { it >= 0 }
                    val limit = num(o["--limit"], 4096, 1, 16384)
                    if (offset == null || limit == null) null else QueryRequest.StateValue(pkg, sessionOf(sess).second, seq, offset, limit)
                }
            }
            "state-history" -> if (p.size < 4 || !sessionOf(sess).first) null else decodeStateId(p[3])?.let { id ->
                opts(p, 4, setOf("--obj", "--after", "--limit"), emptySet())?.let { o ->
                    val obj = o["--obj"]?.toLongOrNull(); val after = o["--after"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } } ?: if (o["--after"] == null) 0L else null
                    val limit = if (o["--limit"]?.toIntOrNull() == 0) null else num(o["--limit"], 200, 1, 2000)
                    if ((o["--obj"] != null && obj == null) || after == null || limit == null) null
                    else QueryRequest.StateHistory(pkg, sessionOf(sess).second, id, obj, after, limit)
                }
            }
            else -> if (p.size < 4 || !sessionOf(sess).first) null else decodeText(p[3])?.let { text ->
                opts(p, 4, setOf("--after", "--limit"), setOf("--ci"))?.let { o ->
                    val after = o["--after"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } } ?: if (o["--after"] == null) 0L else null
                    val limit = if (o["--limit"]?.toIntOrNull() == 0) null else num(o["--limit"], 50, 1, 500)
                    if (after == null || limit == null) null
                    else QueryRequest.StateSearch(pkg, sessionOf(sess).second, text, "--ci" in o, limit, after)
                }
            }
        }
    }

    fun parse(line: String): QueryRequest? {
        val p = tokenize(line) ?: return null
        if (p[0] == "apps") return if (p.size == 1) QueryRequest.Apps else null
        val pkg = p.getOrNull(1)?.takeIf { it.length <= 255 && PackageGuard.isValidName(it) } ?: return null
        return when {
            p[0] == "screen" && p.size == 2 -> QueryRequest.Screen(pkg)
            p[0] == "ui" && p.size == 2 -> QueryRequest.Ui(pkg)
            p[0] == "snapshot" && p.size == 2 -> QueryRequest.Snapshot(pkg)
            p[0] == "shot" && p.size == 3 -> p[2].toLongOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Shot(pkg, it) }
            p[0] == "launch" && p.size >= 3 && (p[2] == "0" || p[2] == "1") -> {
                // tokens opcionales tras trace: main posicional (0|1), nativetls=1, memcap=<mod>, late=1, procs=a,b y/o webviewdbg=1, en cualquier orden.
                val rest = p.drop(3)
                val tls = rest.count { it == "nativetls=1" }
                val mains = rest.filter { it == "0" || it == "1" }
                val memcaps = rest.filter { it.startsWith("memcap=") }
                val memCap = memcaps.firstOrNull()?.removePrefix("memcap=") ?: ""
                val late = rest.count { it == "late=1" }
                val wv = rest.count { it == "webviewdbg=1" }
                val procsToks = rest.filter { it.startsWith("procs=") }
                val procs = procsToks.firstOrNull()?.removePrefix("procs=")?.split(',') ?: emptyList()
                // como ProcPlan del daemon: hasta 8, distintos, del mismo paquete y nunca el principal
                val procsOk = procs.size <= com.lordmacu.inspector.daemon.ProcPlan.MAX_PROCS && procs.distinct().size == procs.size &&
                    procs.all { it != pkg && PackageGuard.isValidProcessName(pkg, it) }
                if (tls <= 1 && mains.size <= 1 && memcaps.size <= 1 && late <= 1 && wv <= 1 && procsToks.size <= 1 && procsOk &&
                    rest.size == tls + mains.size + memcaps.size + late + wv + procsToks.size &&
                    AgentOptions.validMemCap(memCap) && memcaps.all { it.length > "memcap=".length })
                    QueryRequest.Launch(pkg, p[2] == "1", mains.firstOrNull() == "1", tls == 1, memCap, late == 1, procs, wv == 1)
                else null
            }
            p[0] == "reconnect" && p.size == 3 -> p[2].toIntOrNull()?.takeIf { it > 0 }?.let { QueryRequest.Reconnect(pkg, it) }
            p[0] == "exceptions" && p.size == 3 && (p[2] == "live" || p[2].toLongOrNull()?.let { it > 0 } == true) ->
                QueryRequest.Exceptions(pkg, p[2].toLongOrNull())
            p[0] == "summary" && p.size == 3 && (p[2] == "live" || p[2].toLongOrNull()?.let { it > 0 } == true) ->
                QueryRequest.Summary(pkg, p[2].toLongOrNull())
            p[0] == "follow" && p.size >= 4 && (p[2] == "live" || p[2].toLongOrNull()?.let { it > 0 } == true) -> when {
                p.size == 4 -> p[3].toIntOrNull()?.let { QueryRequest.Follow(pkg, p[2].toLongOrNull(), it, null) }
                p.size == 6 && p[3] == "--method" && p[5] == "--ret" && METHOD_TOKEN.matches(p[4]) -> QueryRequest.Follow(pkg, p[2].toLongOrNull(), null, p[4])
                else -> null
            }
            p[0] == "find-value" && (p.size == 4 || (p.size == 5 && p[4] == "--ci")) && sessionOf(p[2]).first ->
                decodeText(p[3])?.let { QueryRequest.FindValue(pkg, sessionOf(p[2]).second, it, p.size == 5) }
            (p[0] == "profile" || p[0] == "jank") && p.size >= 3 && (p[2] == "live" || p[2].toLongOrNull()?.let { it > 0 } == true) -> {
                val sid = p[2].toLongOrNull()
                if (p[0] == "jank") { if (p.size == 3) QueryRequest.Jank(pkg, sid) else null }
                else opts(p, 3, setOf("--tid", "--top"), setOf("--app"))?.let { o ->
                    val tid = o["--tid"]?.toIntOrNull()?.takeIf { it > 0 }
                    val top = num(o["--top"], 20, 1, 200)
                    if ((o["--tid"] != null && tid == null) || top == null) null else QueryRequest.Profile(pkg, sid, tid, top, "--app" in o)
                }
            }
            p[0] == "ui-tap" && p.size >= 2 -> parseUiTap(pkg, p)
            p[0] == "ui-swipe" && p.size >= 2 -> parseUiSwipe(pkg, p)
            p[0] == "ui-input" && p.size >= 2 -> parseUiInput(pkg, p)
            p[0] == "taps" && p.size == 3 && sessionOf(p[2]).first -> QueryRequest.Taps(pkg, sessionOf(p[2]).second)
            p[0] == "tap" && p.size == 4 && sessionOf(p[2]).first -> p[3].toIntOrNull()?.takeIf { it >= 0 }?.let { QueryRequest.Tap(pkg, sessionOf(p[2]).second, it) }
            p[0] == "mapping" && p.size == 4 -> {
                val v = decodeVersion(p[2])
                val n = p[3].toLongOrNull()
                if (v == null || n == null || n <= 0 || n > MAX_MAPPING_BYTES) null else QueryRequest.MappingPut(pkg, v, n)
            }
            p[0] == "allow-call" && p.size == 3 && (p[2] == "on" || p[2] == "off") -> QueryRequest.AllowCall(pkg, p[2] == "on")
            p[0] == "enable" && p.size == 3 && (p[2] == "on" || p[2] == "off") -> QueryRequest.SetEnabled(pkg, p[2] == "on")
            p[0] == "sessions" && p.size == 2 -> QueryRequest.Sessions(pkg)
            p[0] == "anaperf" && p.size == 2 -> QueryRequest.AnalysisPerf(pkg)
            p[0] == "bp" -> parseBp(pkg, p)
            p[0] == "rule" -> parseRule(pkg, p)
            p[0] == "net-rule" -> parseNetRule(pkg, p)
            p[0] == "native-hook" -> parseNativeHook(pkg, p)
            p[0] == "iv" -> parseIv(pkg, p)
            p[0] == "prefs" && p.size in 2..3 -> if (p.size == 2) QueryRequest.Prefs(pkg, null)
                else p[2].takeIf { Regex("^[A-Za-z0-9_.-]{1,200}$").matches(it) }?.let { QueryRequest.Prefs(pkg, it) }
            p[0] == "read-file" && p.size >= 3 -> decodeTextRaw(p[2], true)?.takeIf { it.length <= 300 }?.let { path ->
                opts(p, 3, setOf("--offset", "--len", "--enc"), emptySet())?.let { o ->
                    val off = if (o["--offset"] == null) 0L else o["--offset"]!!.toLongOrNull()?.takeIf { it >= 0 }
                    val len = num(o["--len"], 4096, 1, 65536)
                    val enc = o["--enc"] ?: "text"
                    if (off == null || len == null || enc !in setOf("text", "hex", "base64")) null
                    else QueryRequest.ReadFile(pkg, path, off, len, enc)
                }
            }
            p[0] == "sqlite" && p.size >= 4 -> decodeTextRaw(p[2], true)?.takeIf { it.length <= 300 }?.let { dbp ->
                decodeTextRaw(p[3], token = SQL_QUERY)?.takeIf { it.isNotBlank() && it.length <= 1000 && noControl(it) }?.let { q ->
                    opts(p, 4, setOf("--max"), emptySet())?.let { o ->
                        num(o["--max"], 100, 1, 1000)?.let { max -> QueryRequest.Sqlite(pkg, dbp, q, max) }
                    }
                }
            }
            p[0] == "state" || p[0] == "state-history" || p[0] == "state-search" || p[0] == "state-value" -> parseState(pkg, p)
            else -> parseApi(p[0], pkg, p) ?: parseMemory(p[0], pkg, p)
        }
    }

    fun ok(json: ByteArray): ByteArray = "ok ${json.size}\n".toByteArray() + json

    fun err(msg: String): ByteArray = "err ${msg.replace('\n', ' ').replace('\r', ' ')}\n".toByteArray()
}
