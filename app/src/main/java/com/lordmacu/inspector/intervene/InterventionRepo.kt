package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.store.InterventionStore
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.store.IvParkRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.IvLocal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Intervención de UNA sesión: puntos de parada, reglas de valores y de red. Todo pasa por el permiso por app ([allowed]) y por
 * el bit INTERVENE del agente ([caps]); sin ellos no se manda nada. Las reglas no se heredan: una sesión nueva empieza vacía.
 * Ids (puntos y reglas comparten contador, 1…65534): nunca se reusan dentro de una sesión.
 */
class InterventionRepo(
    private val rpc: AgentRpc,
    private val store: SessionStore,
    private val sessionId: Long,
    private val allowed: () -> Boolean,
    private val caps: () -> Int,
    private val now: () -> Long,
) {
    private val ids = AtomicInteger(0)
    private val onceDone = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val logSeq = AtomicLong(runCatching { InterventionStore.maxLogSeq(store, sessionId) }.getOrDefault(0))
    private val _state = MutableStateFlow(snap(IvState()))
    val state: StateFlow<IvState> = _state

    private fun snap(s: IvState): IvState {
        val a = allowed(); val c = caps()
        return s.copy(allowed = a, caps = c, pendingRelaunch = a && c != 0 && c and AgentMessage.AgentCaps.INTERVENE == 0)
    }

    /** Vuelve a leer el permiso y las capacidades (la pantalla lo llama cuando cambian). */
    fun refresh() { _state.update(::snap) }

    private fun gate() {
        refresh()
        if (!allowed()) throw InterventionException(OFF)
        if (caps() and AgentMessage.AgentCaps.INTERVENE == 0) throw InterventionException(RELAUNCH)
    }

    /** Falla con el mensaje en español si la intervención está apagada o la app no la anunció (para esperas que no mandan nada). */
    fun requireGate() = gate()

    /** Rastro en el dispositivo de que el permiso se cambió desde la PC (`iv allow`). */
    fun logAllowChange(on: Boolean, what: String = "permiso") =
        log(IvLogRow(0, now(), 0, InterventionStore.LOG_ALLOW, if (on) 1 else 0, 0, "$what: " + if (on) "permiso encendido desde la PC" else "permiso apagado desde la PC"))

    private fun nextId(): Int {
        val id = ids.incrementAndGet()
        if (id > MAX_ID) throw InterventionException("Se agotaron los números de reglas de esta sesión ($MAX_ID): reinicia la sesión")
        return id
    }

    private fun checkCond(cond: String) {
        if (!ConditionText.isValid(cond)) throw InterventionException("La condición no es válida: «$cond»")
    }

    /**
     * [undo]: borra lo recién puesto. Si el pedido se cancela (panel cerrado) o expira sin respuesta, el agente pudo haberlo
     * aplicado igual: sin esto la regla seguiría activa pero invisible para la pantalla. Un estado distinto de 0 no lo aplicó.
     */
    private suspend fun send(undo: ((Int) -> ByteArray)? = null, cmd: (Int) -> ByteArray): AgentMessage.ReplyStatus {
        val st = try { rpc.ivCommand(cmd) }
        catch (e: CancellationException) { rollback(undo); throw e }
        catch (e: MemoryException) { if (e.status == 4) rollback(undo); throw InterventionException(e.message ?: "El agente no respondió") }
        if (st.status != 0) throw InterventionException(statusText(st.status, st.message))
        return st
    }

    private suspend fun rollback(undo: ((Int) -> ByteArray)?) {
        if (undo != null) withContext(NonCancellable) { runCatching { rpc.ivCommand(undo) } }
    }

    private fun db(block: () -> Unit) { runCatching(block) }  // el registro no debe tumbar la intervención ni al grabador

    suspend fun addBreakpoint(b: BreakpointSpec): Int {
        gate(); checkCond(b.cond)
        val id = nextId()
        val st = send({ Commands.ivBpClear(it, id) }) { Commands.ivBpSet(it, id, b.classSig, b.method, b.sig, b.line, flags(b.once, b.mainOnly), b.timeoutMs, b.cond, b.action) }
        _state.update { it.copy(breakpoints = it.breakpoints + (id to b), bpPending = if (st.count == 0L) it.bpPending + id else it.bpPending) }
        db { InterventionStore.addRule(store, sessionId, id, InterventionStore.KIND_BP, SpecJson.of(b), now()) }
        return id
    }

    /** Breakpoints que el agente pre-armó al arrancar (ids de [BpConfig.prearmId]): se listan y se quitan como los demás. */
    fun adoptPrearmed(bps: Map<Int, BreakpointSpec>) {
        if (bps.isNotEmpty()) _state.update { it.copy(breakpoints = it.breakpoints + bps) }
    }

    suspend fun removeBreakpoint(id: Int) {
        gate()
        send { Commands.ivBpClear(it, id) }
        _state.update { it.copy(breakpoints = it.breakpoints - id, bpPending = it.bpPending - id) }
        db { InterventionStore.removeRule(store, sessionId, id, now()) }
    }

    /** [parkId] -1 = todos los hilos detenidos. [mode]: 0 continuar, 1 paso dentro, 2 paso por encima, 3 salir del método. */
    suspend fun resume(parkId: Int, mode: Int = 0) {
        gate()
        reapOnce()
        send { Commands.ivResume(it, parkId, mode) }  // el estado lo baja IV_RESUMED
    }

    /** Renueva el plazo del hilo detenido (-1 = todos) sin reanudarlo; el agente aplica un tope duro de 5 min. */
    suspend fun hold(parkId: Int) {
        gate()
        if (!canHold()) throw InterventionException(NO_HOLD)
        send { Commands.ivResume(it, parkId, 4) }
        val t = now()
        _state.update { s -> s.copy(parked = s.parked.mapValues { (k, p) -> if (parkId < 0 || k == parkId) p.copy(renewedMs = t) else p }) }
    }

    fun canHold() = caps() and AgentMessage.AgentCaps.HOLD != 0

    /** Renovación sin esperar (wait/frame): un agente lento o viejo nunca frena la respuesta; sin soporte no hace nada. */
    fun holdQuiet(parkId: Int, scope: kotlinx.coroutines.CoroutineScope) {
        if (!allowed() || !canHold()) return
        scope.launch { runCatching { hold(parkId) } }
    }

    /** Quita de verdad en el agente los `once` que ya dispararon (ya no figuran en el estado); un fallo no importa: el agente los tiene apagados. */
    suspend fun reapOnce() {
        if (!allowed()) return
        for (id in onceDone.toList()) {
            if (!onceDone.remove(id)) continue
            runCatching { send { Commands.ivBpClear(it, id) } }
            db { InterventionStore.removeRule(store, sessionId, id, now()) }
        }
    }

    /** `clear all`: quita todos los puntos (y los `once` ya disparados). Devuelve cuántos. */
    suspend fun clearBreakpoints(): Int {
        gate()
        val ids = _state.value.breakpoints.keys + onceDone
        for (id in ids) { onceDone.remove(id); removeBreakpoint(id) }
        return ids.size
    }

    suspend fun frame(parkId: Int, depth: Int): List<IvLocal> {
        gate()
        return try { rpc.ivInspect(parkId, depth).locals } catch (e: MemoryException) {
            throw InterventionException(if (e.status == 7) "Ese hilo ya no está en pausa (se reanudó)" else e.message ?: "El agente no respondió")
        }
    }

    suspend fun setLocal(parkId: Int, depth: Int, slot: Int, v: InputValue) {
        gate()
        send { Commands.ivSetLocal(it, parkId, depth, slot, v) }
    }

    /** Fuerza el retorno del marco 0 del hilo detenido [parkId] con [v]; el agente lo reanuda tras forzarlo. */
    suspend fun forceReturn(parkId: Int, v: InputValue) {
        gate()
        send { Commands.ivForceReturn(it, parkId, v) }
    }

    suspend fun addRule(r: ValueRuleSpec): Int {
        gate(); checkCond(r.cond)
        val id = nextId()
        send({ Commands.ivRuleClear(it, id) }) { Commands.ivRuleSet(it, id, r.classSig, r.method, r.sig, r.action, r.argIndex, r.value, r.cond, if (r.once) 1 else 0) }
        _state.update { it.copy(rules = it.rules + (id to r)) }
        db { InterventionStore.addRule(store, sessionId, id, InterventionStore.KIND_RULE, SpecJson.of(r), now()) }
        return id
    }

    suspend fun removeRule(id: Int) {
        gate()
        send { Commands.ivRuleClear(it, id) }
        _state.update { it.copy(rules = it.rules - id) }
        db { InterventionStore.removeRule(store, sessionId, id, now()) }
    }

    suspend fun addNetRule(r: NetRuleSpec): Int {
        gate()
        val response = try { HttpResponseBuilder.build(r.status, null, r.headers, r.body) } catch (e: IllegalArgumentException) {
            throw InterventionException(e.message ?: "La respuesta no es válida")
        }
        val id = nextId()
        send({ Commands.ivNetRuleClear(it, id) }) { Commands.ivNetRuleSet(it, id, r.method, r.pattern, if (r.once) 1 else 0, response) }
        _state.update { it.copy(netRules = it.netRules + (id to r)) }
        db { InterventionStore.addRule(store, sessionId, id, InterventionStore.KIND_NET, SpecJson.of(r), now()) }
        return id
    }

    suspend fun removeNetRule(id: Int) {
        gate()
        send { Commands.ivNetRuleClear(it, id) }
        _state.update { it.copy(netRules = it.netRules - id) }
        db { InterventionStore.removeRule(store, sessionId, id, now()) }
    }

    /**
     * Deshace todo (también con el permiso apagado: es la salida). El estado queda vacío aunque el agente no conteste;
     * eso se registra en el log.
     */
    suspend fun undoAll() {
        var note = "deshacer todo"
        if (caps() and AgentMessage.AgentCaps.INTERVENE == 0) note += " (sin conexión con intervención: solo se limpió el estado)"
        else try { send { Commands.ivClearAll(it) } } catch (e: CancellationException) { throw e } catch (e: Exception) {
            note += " (el agente no confirmó: ${e.message})"
        }
        _state.update { snap(it.copy(breakpoints = emptyMap(), bpPending = emptySet(), rules = emptyMap(), netRules = emptyMap(), parked = emptyMap())) }
        val t = now()
        db { InterventionStore.removeRule(store, sessionId, null, t); InterventionStore.resumePark(store, sessionId, null, 2, t) }
        log(IvLogRow(0, t, 0, InterventionStore.LOG_UNDO_ALL, 0, 0, note))
    }

    /** Llamar cuando cambie el permiso: apagarlo con cosas activas las deshace. */
    suspend fun gateChanged() {
        refresh()
        val s = _state.value
        if (!s.allowed && (s.breakpoints.isNotEmpty() || s.rules.isNotEmpty() || s.netRules.isNotEmpty() || s.parked.isNotEmpty())) undoAll()
    }

    private val logQueue = ArrayList<IvLogRow>()
    private var lastFlush = Long.MIN_VALUE

    /** Encola la fila (con su seq, en orden) y escribe el lote si pasaron ≥250 ms desde la última escritura. */
    private fun log(r: IvLogRow) {
        val t = now()
        val due = synchronized(logQueue) { logQueue += r.copy(seq = logSeq.incrementAndGet()); lastFlush == Long.MIN_VALUE || t - lastFlush >= LOG_FLUSH_MS }
        if (due) flush()
    }

    /** Escribe las filas de log pendientes en una transacción (al cerrar la sesión y antes de leer el log). */
    fun flush() = synchronized(flushLock) {  // tomar+escribir juntos: dos flush cruzados dejarían un seq alto antes que uno bajo y el lector (pagina por seq) saltaría el bajo
        val rows = synchronized(logQueue) { lastFlush = now(); logQueue.toList().also { logQueue.clear() } }
        if (rows.isNotEmpty()) db { InterventionStore.addLogs(store, sessionId, rows) }
    }
    private val flushLock = Any()

    /** true si el mensaje era de intervención (ya reflejado en el estado y en el almacén). */
    fun onMessage(m: AgentMessage): Boolean {
        when (m) {
            is AgentMessage.IvParked -> {
                val name = runCatching { InterventionStore.threadName(store, sessionId, m.tid) }.getOrDefault("")
                // `once`: ya disparó, deja de figurar aunque el cliente no reanude (el agente lo tiene apagado; reapOnce lo quita de verdad)
                val fired = m.reason == 0 && _state.value.breakpoints[m.bpId]?.once == true
                if (fired) { onceDone.add(m.bpId); _state.update { it.copy(breakpoints = it.breakpoints - m.bpId, bpPending = it.bpPending - m.bpId) } }
                _state.update {
                    snap(it.copy(parked = it.parked + (m.parkId to ParkState(m.parkId, m.bpId, m.tid, name, m.reason, m.ts, m.timeoutMs, m.frames, m.locals, m.thisHandle, now()))))
                }
                db { InterventionStore.addPark(store, sessionId, IvParkRow(m.parkId, m.bpId, m.tid, name, m.reason, m.ts, m.timeoutMs, m.thisHandle, SpecJson.frames(m.frames), null, null)) }
            }
            is AgentMessage.IvResumed -> {
                val tid = _state.value.parked[m.parkId]?.tid ?: 0
                log(IvLogRow(0, now(), tid, InterventionStore.LOG_RESUMED, 0, m.parkId.toLong(), "reanudado (${RESUME_REASONS.getOrElse(m.reason) { "motivo ${m.reason}" }})"))
                _state.update { snap(it.copy(parked = it.parked - m.parkId)) }
                db { InterventionStore.resumePark(store, sessionId, m.parkId, m.reason, now()) }
            }
            is AgentMessage.IvEvent -> log(IvLogRow(0, now(), m.tid, m.kind, m.ruleId, m.objId, m.detail))
            else -> return false
        }
        return true
    }

    private companion object {
        const val LOG_FLUSH_MS = 250L
        const val MAX_ID = 0xFFFF - BpConfig.MAX_PREARM  // por encima, los ids de los bp pre-armados (BpConfig.prearmId)
        val RESUME_REASONS = listOf("por orden", "tiempo agotado", "deshacer todo", "cliente desconectado")
        const val NO_HOLD = "Este agente no soporta mantener la pausa (hold): actualiza el Inspector y relanza la app"
        const val OFF = "La intervención está apagada para esta app: actívala en Apps"
        const val RELAUNCH = "Relanza la app para intervenir"
        fun flags(once: Boolean, mainOnly: Boolean) = (if (once) 1 else 0) or (if (mainOnly) 2 else 0)
        fun statusText(status: Int, detail: String) = when (status) {
            1 -> "El agente está ocupado: prueba de nuevo"
            2 -> "Esta app no admite intervenir: relánzala con la intervención activada"
            3 -> "Eso ya no existe en la app (se liberó o se reconectó)"
            4 -> "El agente no pudo aplicarlo" + if (detail.isNotEmpty()) ": $detail" else ""
            6 -> detail.ifEmpty { "Pedido inválido" }
            else -> "Error de intervención ($status)" + if (detail.isNotEmpty()) ": $detail" else ""
        }
    }
}
