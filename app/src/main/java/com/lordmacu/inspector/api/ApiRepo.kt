package com.lordmacu.inspector.api

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.WireValue

/** Lo que devuelve `get`: [type] con nombres reales, [handle] 0 si el valor no es un objeto. */
data class GetOut(val type: String, val value: WireValue, val handle: Long)

/**
 * Resultado de `call`. [status]: `ok`, `exception` (la app lanzó: [excClass]/[excMessage]) o `timeout` (la llamada venció;
 * en la app puede seguir corriendo). Los demás fallos del agente salen como [ApiException].
 */
data class CallOut(
    val status: String, val value: WireValue, val handle: Long, val excClass: String?, val excMessage: String?,
    val ms: Double, val note: String? = null, val reqId: Int = 0,
)

/**
 * Leer campos y llamar métodos de la app con nombres reales. `get` no usa comando propio del agente: reutiliza las vistas de
 * memoria ([MemoryRepo]); `call` y `methods` van por [AgentRpc]. [allowCall] es el permiso por app del Inspector (si está
 * apagado no se manda ni un byte) y [caps] las capacidades de la conexión (CALL solo existe si la app se lanzó con `allow call`).
 */
class ApiRepo(
    private val rpc: AgentRpc,
    private val names: NameResolver,
    private val d: Deobfuscator?,
    private val memory: MemoryRepo,
    private val allowCall: () -> Boolean,
    private val caps: () -> Int,
) {
    private fun obfSig(real: String): String {
        val sig = "L" + real.replace('.', '/') + ";"
        return d?.obfClass(sig) ?: sig
    }

    private suspend fun <T> guard(f: suspend () -> T): T = try { f() } catch (e: MemoryException) {
        throw ApiException(if (e.status == 3) GONE else e.message ?: "Error de la API")
    }

    // ------------------------------------------------------------------ get

    /** `com.x.Config.MODO` (estático), `#12.valor.x` (desde un handle) o `com.x.Token@1a2b.campo` (desde un objeto por hash). */
    suspend fun get(target: String): GetOut {
        if (target.isEmpty()) throw ApiException("Indica qué leer: Clase.CAMPO, #handle.campo o Clase@hash.campo")
        val root: String
        val path: List<String>
        when {
            target.startsWith("#") -> {
                val parts = target.drop(1).split('.')
                if (parts[0].toLongOrNull()?.let { it > 0 } != true) throw ApiException("Handle inválido: $target")
                root = "#" + parts[0]; path = parts.drop(1)
            }
            '@' in target -> {
                val cls = target.substringBefore('@')
                val rest = target.substringAfter('@').split('.')
                if (cls.isEmpty() || !HEX.matches(rest[0])) throw ApiException("Objeto inválido: $target (usa Clase@hash con el hash en hexadecimal)")
                root = "$cls@${rest[0]}"; path = rest.drop(1)
            }
            else -> { root = ""; path = target.split('.') }
        }
        if (root.isEmpty()) return getStatic(path) else {
            if (path.size > MAX_HOPS) throw tooDeep()
            if (path.any { it.isEmpty() }) throw ApiException("Ruta inválida: $target")
            return guard { walk(openRoot(root), path, target) }
        }
    }

    private fun tooDeep() = ApiException("La ruta tiene demasiados saltos (máx. $MAX_HOPS)")

    private suspend fun openRoot(root: String): AgentMessage.HeapObject =
        if (root.startsWith("#")) memory.open(root.drop(1).toLong(), null).value
        else {
            val cls = root.substringBefore('@')
            val hash = root.substringAfter('@').toLong(16).toInt()
            memory.find(cls, 1, false, hash).objects.firstOrNull()
                ?: throw ApiException("No hay un objeto $root: puede haberse liberado, o el hash no es el hexadecimal (hashHex)")
        }

    /** Estático: hay que adivinar dónde termina la clase y empieza el campo; se prueba de la clase más larga a la más corta. */
    private suspend fun getStatic(segs: List<String>): GetOut {
        if (segs.size < 2 || segs.any { it.isEmpty() }) throw ApiException("Indica Clase.CAMPO (la clase completa, con su paquete)")
        val ks = (segs.size - 1 downTo 1).filter { segs.size - it <= MAX_HOPS }
        if (ks.isEmpty()) throw tooDeep()
        // las clases suelen empezar con mayúscula: esas primero; el resto solo si ninguna resuelve
        val ordered = ks.filter { segs[it - 1].firstOrNull()?.isUpperCase() == true } + ks.filter { segs[it - 1].firstOrNull()?.isUpperCase() != true }
        var lastErr: ApiException? = null
        for (k in ordered.take(MAX_STATIC_TRIES)) {
            val cls = segs.take(k).joinToString(".")
            val views = try { memory.statics(cls) } catch (e: MemoryException) {
                if (e.status == 3) { if (lastErr == null) lastErr = ApiException("La clase $cls no está cargada en la app (escríbela completa, con su paquete)"); continue }
                throw ApiException(e.message ?: "Error de la API")
            }
            val view = views.objects.firstOrNull { it.size and 4L != 0L } ?: views.objects.firstOrNull() ?: continue
            if (view.fields.none { it.name == segs[k] }) { if (lastErr == null) lastErr = noField(segs[k], cls); continue }
            return guard { walk(view, segs.drop(k), cls) }
        }
        throw lastErr ?: ApiException("La clase ${segs.dropLast(1).joinToString(".")} no está cargada en la app (escríbela completa, con su paquete)")
    }

    private fun noField(name: String, where: String) = ApiException("No existe el campo $name en $where")

    /** Cada salto es un OBJ_OPEN del campo anterior; el último campo se lee sin abrirlo (salvo para dar su handle). */
    private suspend fun walk(start: AgentMessage.HeapObject, path: List<String>, label: String): GetOut {
        if (path.isEmpty()) return GetOut(start.classSig, WireValue.Obj(start.classSig, start.hash), start.handle)
        var cur = start
        for ((i, seg) in path.withIndex()) {
            val idx = cur.fields.indexOfFirst { it.name == seg }
            if (idx < 0) throw noField(seg, if (i == 0) label else path.take(i).joinToString(".").let { "$label.$it" })
            val f = cur.fields[idx]
            val last = i == path.size - 1
            val isRef = f.value is WireValue.Obj || f.value is WireValue.Arr
            if (last) {
                val handle = if (isRef) try { memory.open(cur.handle, idx).value.handle } catch (_: MemoryException) { 0L } else 0L
                return GetOut(f.type, f.value, handle)
            }
            if (!isRef) throw ApiException("No se puede seguir por $seg: es ${if (f.value == WireValue.Null) "null" else "un valor simple (${f.type})"}")
            cur = memory.open(cur.handle, idx).value
        }
        throw IllegalStateException()
    }

    // -------------------------------------------------------------- methods

    suspend fun methods(realClass: String, inherited: Boolean = false): List<Candidate> {
        val r = guard { rpc.methods(obfSig(realClass), inherited) }
        when (r.status) {
            0, 5 -> Unit
            3 -> throw ApiException("La clase $realClass no está cargada en la app (escríbela completa, con su paquete)")
            10 -> throw ApiException("Nombre de clase ambiguo: $realClass")
            else -> throw ApiException("No se pudieron listar los métodos de $realClass (estado ${r.status})")
        }
        return r.methods.map {
            Candidate(it.cls, it.name, it.sig, it.modifiers and STATIC != 0, d?.realMethod(it.cls, it.name, it.sig)?.name ?: it.name)
        }
    }

    // ----------------------------------------------------------------- call

    /**
     * [target] = `com.x.Calculadora.sumar`; [on] = `#12` o `Clase@hash` (el objeto receptor; sin él solo métodos estáticos);
     * [sig] fija la sobrecarga. Sin permiso o sin capacidad responde sin mandar nada al agente.
     */
    suspend fun call(
        target: String, args: List<JsonValue>, on: String?, onMain: Boolean = false, timeoutMs: Int = 5_000, sig: String? = null, newInst: Boolean = false, pin: Boolean = false, observe: Boolean = false, construct: Boolean = false,
    ): CallOut {
        if (!allowCall()) throw ApiException(REFUSED)
        if (caps() and AgentMessage.AgentCaps.CALL == 0) throw ApiException(RELAUNCH)
        if (observe && caps() and AgentMessage.AgentCaps.CALL_OBSERVE == 0) throw ApiException("El agente de esta app es anterior: reinicia la app con el Inspector actual para usar --observe")
        if (construct) {  // target = clase completa; sig = descriptor del ctor (por defecto ()V); el agente usa API_CONSTRUCT
            if (args.size > Commands.MAX_CALL_ARGS) throw ApiException("Demasiados argumentos (máx. ${Commands.MAX_CALL_ARGS})")
            val csig = sig ?: "()V"
            val cin = ArgParser.convert(csig, args) { ref -> handleOf(ref) }
            val cr = guard { rpc.call(obfSig(target), "<init>", csig, false, 0L, onMain, timeoutMs, cin, false, pin, observe, true) }
            val cms = cr.durationNs / 1e6
            return when (cr.status) {
                0 -> CallOut("ok", cr.value, cr.handle, null, null, cms, cr.excMessage.takeIf { it.isNotBlank() })
                11 -> CallOut("exception", WireValue.Void, 0, realExc(cr.excClass), cr.excMessage, cms)
                12 -> CallOut("timeout", WireValue.Void, 0, null, null, cms, "La llamada venció a los $timeoutMs ms; puede seguir corriendo en la app")
                else -> throw ApiException(callError(cr.status, cr.excMessage))
            }.copy(reqId = cr.reqId)
        }
        val cls = target.substringBeforeLast('.', "")
        val name = target.substringAfterLast('.')
        if (cls.isEmpty() || name.isEmpty()) throw ApiException("Indica Clase.método, por ejemplo com.x.Calculadora.sumar")
        if (args.size > Commands.MAX_CALL_ARGS) throw ApiException("Demasiados argumentos (máx. ${Commands.MAX_CALL_ARGS})")
        // Declarados primero: la lista heredada puede truncarse (p. ej. WebView >500) y perder un método PROPIO como
        // setWebContentsDebuggingEnabled; solo si no está declarado se cae a la heredada.
        // El nombre real gana: llamar al real `b` no debe invocar otro método que R8 ofuscó a `b`; lo ofuscado solo si no hay real.
        val byReal = { c: Candidate -> c.realName == name }
        val byObf = { c: Candidate -> c.name == name }
        val cands = methods(cls, false).filter(byReal).ifEmpty { methods(cls, true).filter(byReal) }
            .ifEmpty { methods(cls, false).filter(byObf) }.ifEmpty { methods(cls, true).filter(byObf) }
        if (cands.isEmpty()) throw ApiException("No existe el método $name en $cls (usa methods para ver los que hay; si la clase tiene muchos métodos heredados, pasa --sig)")
        // --sig puede venir con nombres reales (como los muestra methods) o crudos
        val rawSig = sig?.let { s -> cands.firstOrNull { it.sig == s || realSig(it.sig) == s }?.sig ?: s }
        val c = OverloadPicker.pick(cands, args, on == null && !newInst, rawSig)
        val resolve: suspend (String) -> Long = { ref -> handleOf(ref) }
        val receiver = when {
            c.isStatic -> 0L
            newInst -> 0L  // el agente usa API_NEW_INST para crear la instancia
            else -> handleOf(on ?: throw ApiException("${c.realName} es de instancia: indica el objeto con --on (o usa --on-new para crear una instancia temporal)"))
        }
        val inputs = ArgParser.convert(c.sig, args, resolve)
        val r = guard { rpc.call(c.classSig, c.name, c.sig, c.isStatic, receiver, onMain, timeoutMs, inputs, newInst, pin, observe) }
        val ms = r.durationNs / 1e6
        return when (r.status) {
            0 -> CallOut("ok", r.value, r.handle, null, null, ms, r.excMessage.takeIf { it.isNotBlank() })  // el agente avisa aquí si no pudo fijar
            11 -> CallOut("exception", WireValue.Void, 0, realExc(r.excClass), r.excMessage, ms)
            12 -> CallOut("timeout", WireValue.Void, 0, null, null, ms, "La llamada venció a los $timeoutMs ms; puede seguir corriendo en la app")
            else -> throw ApiException(callError(r.status, r.excMessage))
        }.copy(reqId = r.reqId)
    }

    private fun detailOf(d: String) = if (d.isBlank()) "" else ": " + Compact.text(d).first

    /** Firma con los nombres reales de las clases (`(Lcom/x/Y;I)V`); sin mapping queda igual. */
    fun realSig(sig: String): String = Regex("L([^;]+);").replace(sig) { m -> "L" + names.cls("L" + m.groupValues[1] + ";").replace('.', '/') + ";" }

    private fun realExc(sig: String) = if (sig.startsWith("L") && sig.endsWith(";")) names.cls(sig) else sig

    /** `#n` o `Clase@hash` → handle del agente (el hash se busca en el heap). */
    private suspend fun handleOf(ref: String): Long {
        if (ref.startsWith("#")) return ref.drop(1).toLongOrNull()?.takeIf { it > 0 } ?: throw ApiException("Handle inválido: $ref")
        val cls = ref.substringBefore('@')
        val hash = ref.substringAfter('@', "").takeIf { HEX.matches(it) }?.toLong(16)?.toInt()
            ?: throw ApiException("Objeto inválido: $ref (usa #n o Clase@hash con el hash en hexadecimal)")
        return guard {
            memory.find(cls, 1, false, hash).objects.firstOrNull()?.handle
                ?: throw ApiException("No hay un objeto $ref: puede haberse liberado, o el hash no es el hexadecimal (hashHex)")
        }
    }

    private fun callError(status: Int, detail: String) = when (status) {
        1 -> "La app está ocupada con otra llamada; reintenta en un momento"
        2 -> "Esta app no admite llamar métodos: relánzala con «Permitir llamar» activo"
        3 -> "El método o el objeto ya no existe en la app (GC: fija el objeto con pin o con call --pin; o vuelve a buscarlo)"
        6 -> "Argumentos incoherentes con el método (estático o de instancia, o un valor que no corresponde)" + detailOf(detail)
        8 -> "Un argumento no es del tipo que pide el método" + detailOf(detail)
        9 -> "La app no permite llamar métodos: actívalo en Apps y relánzala"
        10 -> "Firma ambigua: indica cuál sobrecarga con --sig"
        else -> "Error al llamar el método (estado $status)"
    }

    companion object {
        const val REFUSED = "Llamar métodos está apagado para esta app: actívalo en Apps"
        const val RELAUNCH = "Relanza la app: se abrió sin el permiso de llamar métodos (actívalo en Apps y vuelve a abrirla desde el Inspector)"
        const val MAX_HOPS = 8
        private const val MAX_STATIC_TRIES = 6
        private const val STATIC = 0x8
        private const val GONE = "El objeto ya no existe (GC): fíjalo con pin o con call --pin (también se pierde si la app se reconectó)"
        private val HEX = Regex("^[0-9a-fA-F]{1,8}$")
    }
}
