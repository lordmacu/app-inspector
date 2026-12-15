package com.lordmacu.inspector.wire

/** Prefijo con el que el agente anuncia un gancho que no pudo armar (agent/src/hooktable.h kUnavailablePrefix). */
const val UNAVAILABLE_PREFIX = "(no disponible) "

/** Prefijo de un gancho apagado por una opción del agente (exc=...; hooktable.h kDisabledPrefix): no cambia en la sesión. */
const val DISABLED_PREFIX = "(desactivado) "

sealed interface AgentMessage {
    data class Hello(val version: Int, val pid: Int, val processName: String, val captureOn: Boolean) : AgentMessage
    data class MethodDef(val key: Long, val classSig: String, val name: String, val sig: String) : AgentMessage
    data class ThreadName(val tid: Int, val name: String) : AgentMessage
    data class Enter(val ts: Long, val tid: Int, val depth: Int, val key: Long, val args: List<WireValue>) : AgentMessage
    data class Exit(val ts: Long, val tid: Int, val depth: Int, val key: Long, val threw: Boolean, val value: WireValue) : AgentMessage
    /** Descartes acumulados. v1 solo trae el total (todo es traza); v2 trae el desglose por canal. */
    data class Dropped(val total: Long, val trace: Long = total, val hooks: Long = 0) : AgentMessage

    /** Definición de un gancho (protocolo v2): llega antes de sus [Hook]. */
    data class HookDef(val hookId: Int, val category: String, val name: String) : AgentMessage

    /** Evento de un gancho (protocolo v2). [phase]: 0 entrada, 1 retorno. [objId]: identidad del socket/objeto. */
    data class Hook(
        val ts: Long, val tid: Int, val hookId: Int, val phase: Int, val objId: Long, val values: List<WireValue>,
    ) : AgentMessage

    /** Respuesta a un comando con `reqId` (protocolo v3, convención `reqId` de https://lordmacu.github.io/app-inspector/guias/protocolo/). */
    sealed interface Reply : AgentMessage { val reqId: Int }

    /**
     * Respuesta a HOOKS_ADD (protocolo v3). [status]: 0 ok, 1 rechazado (más de 64 líneas), 2 sin breakpoints.
     * [results] en el orden pedido.
     */
    data class HooksResult(override val reqId: Int, val status: Int, val results: List<HookAddResult>) : Reply

    /** Capacidades del agente (protocolo v3, 0x0B): HEAP = 1, ALLOC = 2, CAPTURE = 64, HEAP_TEXT = 128, STATE = 256 (vigilar campos), STATE_CMDS = 512 (comandos de estado), STATE_FW = 1024 (contenedores estándar; solo con el motor de ganchos dinámicos listo). Control, no se graba. */
    data class AgentCaps(val bits: Int) : AgentMessage {
        companion object { const val HEAP = 1; const val ALLOC = 2; const val CAPTURE = 64; const val HEAP_TEXT = 128
            const val STATE = 256; const val STATE_CMDS = 512; const val STATE_FW = 1024; const val HOLD = 2048; const val CLASSES_ASSIGNABLE = 4096; const val NATIVE_FIND_RANGE = 8192; const val NHOOK_INSN = 262144; const val DEX_SCAN = 65536; const val CALL_OBSERVE = 131072; const val CLASSES_DECLARES = 16384; const val CLASSES_ANNOTATIONS = 32768; const val CLASSES_ALL = 524288; const val CLASS_DUMP = 1048576
            const val CALL = 32; const val INTERVENE = 4; const val STEP = 8; const val EARLY_RETURN = 16
        }
    }

    /** REPLY_STATUS (0x0C). [status]: 0 ok, 1 ocupado, 2 no soportado, 3 no existe, 4 error JVMTI, 5 truncado, 6 argumento inválido. */
    data class ReplyStatus(
        override val reqId: Int, val status: Int, val count: Long, val pauseNs: Long, val message: String,
        /** Cola opcional (agente nuevo): hasta dónde llegó un recorrido recortado del heap (`scannedTo`); 0 = no viene. */
        val cursor: Long = 0,
    ) : Reply

    data class HeapHistoResult(
        override val reqId: Int, val pauseNs: Long, val objects: Long, val bytes: Long, val rows: List<HistoRow>,
    ) : Reply

    /** HEAP_OBJECT (0x0E). [arrayLen] null si no es arreglo; [statics]: vista de estáticos (largoArreglo 0xFFFFFFFE, [size] = estado de la clase). */
    data class HeapObject(
        override val reqId: Int, val handle: Long, val classSig: String, val hash: Int, val size: Long,
        val arrayLen: Int?, val from: Int, val fields: List<HeapField>, val statics: Boolean = false,
    ) : Reply

    data class HeapRefs(override val reqId: Int, val status: Int, val refs: List<HeapRef>) : Reply

    data class AllocStats(
        override val reqId: Int, val status: Int, val durationNs: Long, val sampleEvery: Int, val totalCount: Long,
        val totalBytes: Long, val sampled: Long, val lost: Long, val classes: List<HistoRow>, val sites: List<AllocSite>,
    ) : Reply

    /** Conjunto COMPLETO de librerías nativas de red (protocolo v3, 0x0A); el último reemplaza al anterior. */
    data class NativeLibs(val libs: List<NativeLib>) : AgentMessage

    // Intervención (fase 7, 0x11-0x14; https://lordmacu.github.io/app-inspector/guias/protocolo/). Solo si AGENT_CAPS anunció INTERVENE.

    /** IV_PARKED: un hilo quedó detenido en el punto de parada [bpId]. [reason]: 0 punto de parada, 1 paso. [thisHandle] 0 = sin this. */
    data class IvParked(
        val parkId: Int, val bpId: Int, val reason: Int, val ts: Long, val tid: Int, val timeoutMs: Int, val thisHandle: Long,
        val frames: List<IvFrameInfo>, val locals: List<IvLocal>,
    ) : AgentMessage

    /** IV_RESUMED: el hilo [parkId] siguió. [reason]: 0 orden, 1 tiempo agotado, 2 deshacer todo, 3 cliente desconectado. */
    data class IvResumed(val parkId: Int, val reason: Int, val pauseNs: Long) : AgentMessage

    /** IV_FRAME: locales del marco [depth] de un hilo detenido (respuesta a IV_INSPECT). */
    data class IvFrame(override val reqId: Int, val parkId: Int, val depth: Int, val locals: List<IvLocal>) : Reply

    /** IV_EVENT: algo que el agente hizo o rechazó ([kind], ver https://lordmacu.github.io/app-inspector/guias/protocolo/). Canal de ganchos. */
    data class IvEvent(val ts: Long, val tid: Int, val kind: Int, val ruleId: Int, val objId: Long, val detail: String) : AgentMessage

    // API (fase 9, 0x16-0x17; https://lordmacu.github.io/app-inspector/guias/protocolo/). 0x15 reservado sin uso.

    /**
     * CALL_RESULT (0x16). [status]: 0 ok, 1 ocupado, 2 no soportado, 3 no existe, 6 argumento inválido, 8 tipo incompatible,
     * 9 no permitido, 10 firma ambigua, 11 la app lanzó ([excClass], [excMessage]), 12 venció el tiempo. [handle] != 0: objeto devuelto.
     */
    data class CallResult(
        override val reqId: Int, val status: Int, val durationNs: Long, val handle: Long, val value: WireValue,
        val excClass: String, val excMessage: String,
    ) : Reply

    /** METHODS (0x17): respuesta a CLASS_METHODS. [status]: 0 ok, 3 la clase no existe, 5 lista truncada (no cupo en 64 KiB), 10 firma ambigua. */
    data class Methods(override val reqId: Int, val status: Int, val methods: List<MethodInfo>) : Reply

    /** MODULES (0x18): módulos nativos cargados (`dl_iterate_phdr`). */
    data class Modules(override val reqId: Int, val modules: List<NativeModule>) : Reply

    /** NATIVE_BYTES (0x19): bytes crudos leídos de [address]. Un error llega como REPLY_STATUS. */
    class NativeBytes(override val reqId: Int, val address: Long, val data: ByteArray) : Reply

    /** HANDLE_BYTES (0x1C): trozo [off, off+data.size) de un handle. [kind] 0 String utf-8, 1 byte[], 2 char[] utf-16le, 3 arreglo primitivo le; [total] en bytes. */
    class HandleBytes(override val reqId: Int, val kind: Int, val total: Long, val off: Long, val data: ByteArray) : Reply

    /** NATIVE_HITS (0x1A): coincidencias de NATIVE_FIND; [truncated] = se alcanzó un tope (hits, bytes o tiempo); [scanned] = bytes escaneados; [scannedTo] = dirección desde donde reanudar (cola opcional; 0 = agente viejo). */
    class NativeHits(override val reqId: Int, val truncated: Boolean, val scanned: Long, val hits: List<NativeHit>, val scannedTo: Long = 0) : Reply

    /** DEX_HITS (0x1E): dex hallados en memoria; [nextFrom] = dirección desde donde seguir si [truncated]. */
    class DexHits(override val reqId: Int, val truncated: Boolean, val scanned: Long, val nextFrom: Long, val hits: List<DexHit>) : Reply

    /** NATIVE_HOOK_LIST (0x1B): ganchos nativos instalados. */
    data class NativeHookList(override val reqId: Int, val hooks: List<NativeHook>) : Reply

    /** CLASSES (0x1D): clases que casan el predicado de inspector_classes. [total] = coincidencias desde `from` en adelante (aunque la lista se recorte); [scannedTo] = índice hasta donde se recorrió. */
    class ClassList(override val reqId: Int, val truncated: Boolean, val total: Int, val scannedTo: Int, val classes: List<ClassInfo>, val nativeSkipped: Int = 0, val annotations: List<ClassAnn> = emptyList()) : Reply

    /** Tipo que esta versión no conoce (protocolo más nuevo): se salta y se cuenta, nunca tumba la sesión. */
    class Unknown(val type: Int, val payload: ByteArray) : AgentMessage {
        override fun toString() = "Unknown(type=0x%02x, ${payload.size} bytes)".format(type)
    }

    companion object {
        /** Versión máxima del protocolo que entiende el Inspector (HELLO.version). Ver https://lordmacu.github.io/app-inspector/guias/protocolo/. */
        const val PROTOCOL_VERSION = 3
    }
}

/** Un hit de NATIVE_FIND: [ctx] = bytes alrededor, el patrón empieza en [ctx] `[patOff]`. */
class NativeHit(val address: Long, val patOff: Int, val ctx: ByteArray)

/** Un dex de DEX_HITS: [flags] bit0 checksum correcto, bit1 respaldado por archivo; [ver] 0 = cdex (no se baja). */
data class DexHit(val address: Long, val size: Long, val ver: Int, val flags: Int, val region: String)

/** Un módulo de MODULES: [name] = nombre de archivo, [path] = dlpi_name, [base] = dirección de carga, [size] = extensión de los PT_LOAD. */
data class NativeModule(val name: String, val path: String, val base: Long, val size: Long)

/** Un gancho nativo de NATIVE_HOOK_LIST: [id] = ranura 0..7, [desc] = `módulo+0xoff`, [dump] = `x0:32,...`, [hits] = disparos. */
data class NativeHook(val id: Int, val addr: Long, val desc: String, val dump: String, val hits: Long)

/** Un método de METHODS: [modifiers] = `GetMethodModifiers` (0x8 estático). */
data class MethodInfo(val cls: String, val name: String, val sig: String, val modifiers: Int)

/** Una clase de CLASSES: [cls]/[superName] = firmas JNI, [interfaces] = firmas JNI, [methods] = los que casan con su descriptor completo. */
data class ClassInfo(val cls: String, val superName: String, val interfaces: List<String>, val methods: List<ClassMember>)

/** Cola de CLASSES modo anotado: [hit] = índice en `classes`, [kind] 0 clase / 1 método / 2 campo / 3 parámetro, [member] = "" | "nombre(sig)" | "nombre:tipo" | "nombre(sig)#i", [text] = toString de la anotación. */
data class ClassAnn(val hit: Int, val kind: Int, val member: String, val text: String)

/** Un método que casa en CLASSES: [name] + [sig] (descriptor JNI completo, para fijar la sobrecarga al capturar). */
data class ClassMember(val name: String, val sig: String)

data class IvFrameInfo(val cls: String, val method: String, val sig: String, val location: Long, val line: Int)
data class IvLocal(val name: String, val sig: String, val slot: Int, val handle: Long, val value: WireValue)

/** Una línea de HOOKS_ADD. [state]: 0 instalado, 1 pendiente, 2 no disponible, 3 línea inválida (`hookId` 0xFFFF). */
data class HookAddResult(val hookId: Int, val state: Int)

data class HistoRow(val classSig: String, val count: Long, val bytes: Long)
/** [owner] = clase que declara el campo (firma del agente); null = agente viejo, se asume la clase real del objeto. */
data class HeapField(val name: String, val type: String, val value: WireValue, val owner: String? = null)

/** [kind]: 0 campo de objeto, 1 raíz JNI global, 2 clase del sistema, 3 hilo, 4 local de pila, 5 monitor, 6 otra raíz. */
data class HeapRef(val kind: Int, val handle: Long, val classSig: String, val hash: Int, val via: String)
data class AllocFrame(val cls: String, val method: String, val line: Int, val pc: Int = -1)
data class AllocSite(val classSig: String, val count: Long, val bytes: Long, val frames: List<AllocFrame>)

/** [kind]: 1 flutter, 2 dart-aot, 3 cronet, 4 ssl-propio, 5 unity, 6 webview; otro (agente más nuevo) = "nativa". */
data class NativeLib(val kind: Int, val name: String, val path: String) {
    val kindLabel: String get() = when (kind) {
        1 -> "flutter"; 2 -> "dart-aot"; 3 -> "cronet"; 4 -> "ssl-propio"; 5 -> "unity"; 6 -> "webview"; else -> "nativa"
    }
}
