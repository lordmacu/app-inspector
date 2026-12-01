package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.SessionStoreTooNewException
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.ProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

interface AgentLink {
    fun send(frame: ByteArray)
    fun messages(): Flow<AgentMessage>
    fun close()
}

private class LaunchFailure(msg: String) : Exception(msg)

/** Orquesta lanzamientos: dueño de `capturing` y del ciclo STARTING/RECORDING/ENDED/FAILED. */
class SessionController(
    private val scope: CoroutineScope,
    private val recorder: SessionRecorder,
    private val resolve: suspend (String) -> Pair<String, FilterSet>,
    private val daemonLaunch: (String, Boolean, List<String>, Int) -> Result<Int>,
    private val connect: (Int) -> AgentLink,
    /** Modo de excepciones del agente para esa app (0/1/2). */
    private val excMode: suspend (String) -> Int = { 1 },
    private val clock: () -> Long = System::currentTimeMillis,
    private val newBrake: () -> AutoBrake = { AutoBrake() },
    /** true si la app sigue viva y su @inspector.<pid> acepta conexiones (bloqueante, corto). */
    private val probe: (Int) -> Boolean = { false },
) {
    private val lock = Any()
    private val gens = HashMap<String, Int>()
    private val jobs = HashMap<String, Job>()
    private val links = HashMap<String, AgentLink>()
    private val versions = HashMap<String, String>()
    private val brakes = HashMap<String, AutoBrake>()
    private val pids = HashMap<String, Int>()
    private val _live = MutableStateFlow<Map<String, LiveSession>>(emptyMap())
    val live: StateFlow<Map<String, LiveSession>> = _live

    private fun update(gen: Int, pkg: String, f: (LiveSession?) -> LiveSession) = synchronized(lock) {
        if (gens[pkg] == gen) _live.update { it + (pkg to f(it[pkg])) }
    }

    private fun fail(gen: Int, pkg: String, msg: String) = update(gen, pkg) {
        (it ?: LiveSession(pkg, 0, 0, 0, false)).copy(state = SessionState.FAILED, error = msg)
    }

    private fun disconnected(gen: Int, pkg: String, pid: Int, msg: String) = update(gen, pkg) {
        (it ?: LiveSession(pkg, 0, 0, 0, false)).copy(state = SessionState.DISCONNECTED, error = msg, capturing = false, pid = pid)
    }

    /** Una sesión por lanzamiento; relanzar la misma app cierra la anterior. */
    fun launch(pkg: String, traceFromStart: Boolean) = start(pkg, traceFromStart, reconnectPid = null)

    /**
     * Tras reiniciarse el Inspector (su proceso murió con apps grabando): si [pkg] no tiene sesión en este
     * controlador y su agente sigue vivo en [pid], queda DISCONNECTED para ofrecer "Reconectar".
     */
    fun adoptOrphan(pkg: String, pid: Int, msg: String) = synchronized(lock) {
        if (pkg in jobs || _live.value[pkg] != null) return@synchronized
        val gen = (gens[pkg] ?: 0) + 1
        gens[pkg] = gen
        pids[pkg] = pid
        _live.update { it + (pkg to LiveSession(pkg, 0, 0, 0, false, SessionState.DISCONNECTED, error = msg, pid = pid)) }
    }

    /**
     * Vuelve a conectar con el agente de una app que sigue viva (sin relanzarla): nueva sesión, captura apagada
     * (el agente la apaga al perder al cliente). [pid] null = el último conocido para [pkg].
     */
    fun reconnect(pkg: String, pid: Int? = null) {
        val p = pid ?: synchronized(lock) { pids[pkg] } ?: return
        start(pkg, false, reconnectPid = p)
    }

    private fun start(pkg: String, trace: Boolean, reconnectPid: Int?) {
        val job: Job
        synchronized(lock) {
            val gen = (gens[pkg] ?: 0) + 1
            gens[pkg] = gen
            val prev = jobs[pkg]
            _live.update { it + (pkg to LiveSession(pkg, 0, 0, 0, trace, SessionState.STARTING, pid = reconnectPid ?: 0)) }
            job = scope.launch(start = CoroutineStart.LAZY) { run(gen, pkg, trace, prev, reconnectPid) }
            jobs[pkg] = job
        }
        job.start()
    }

    /** Enlace perdido: si la app sigue viva queda DISCONNECTED (se puede reconectar); si no, FAILED. */
    private fun lost(gen: Int, pkg: String, pid: Int, link: AgentLink?, msg: String) {
        runCatching { link?.close() }
        if (pid > 0 && runCatching { probe(pid) }.getOrDefault(false)) disconnected(gen, pkg, pid, msg) else fail(gen, pkg, msg)
    }

    private suspend fun run(gen: Int, pkg: String, trace: Boolean, prev: Job?, reconnectPid: Int?) {
        var link: AgentLink? = null
        var pid = reconnectPid ?: 0
        try {
            prev?.cancelAndJoin()
            val (version, filters) = resolve(pkg)
            synchronized(lock) { versions[pkg] = version }
            if (reconnectPid == null) {
                pid = daemonLaunch(pkg, trace, filters.include, excMode(pkg)).getOrElse { throw LaunchFailure("daemon: ${it.message}") }
            }
            synchronized(lock) { pids[pkg] = pid }
            val l = try { connect(pid) } catch (e: IOException) {
                throw LaunchFailure(if (reconnectPid != null) "reconectar: la app ya no está viva (${e.message})" else "connect: ${e.message}")
            }
            link = l
            synchronized(lock) { links[pkg] = l }
            l.send(Commands.filters(filters.include, filters.exclude))
            if (trace) l.send(Commands.start())
            update(gen, pkg) { (it ?: LiveSession(pkg, 0, 0, 0, trace)).copy(state = SessionState.RECORDING, pid = pid) }
            val brake = newBrake()
            synchronized(lock) { brakes[pkg] = brake }
            recorder.record(pkg, version, pid, l.messages()) { s ->
                val rate = if (s.state == SessionState.RECORDING) brake.sample(clock(), s.eventCount + s.dropped) else null
                if (rate != null) {
                    // Demasiados eventos: se pausa la captura para que la app siga usable.
                    runCatching { l.send(Commands.stop()) }
                    update(gen, pkg) { s.copy(capturing = false, error = null, notice = AutoBrake.notice(rate)) }
                } else {
                    update(gen, pkg) { cur -> s.copy(capturing = cur?.capturing ?: trace, error = null, notice = cur?.notice) }
                }
            }
            // Fin limpio del flujo: si la app sigue viva (el agente cortó al cliente), se puede reconectar.
            runCatching { l.close() }
            if (runCatching { probe(pid) }.getOrDefault(false)) disconnected(gen, pkg, pid, "el agente cerró la conexión")
        } catch (e: CancellationException) {
            throw e
        } catch (e: LaunchFailure) {
            fail(gen, pkg, e.message ?: "launch")
        } catch (e: SessionStoreTooNewException) {
            fail(gen, pkg, e.message ?: "base de sesiones más nueva")
        } catch (e: UnsupportedProtocolException) {
            fail(gen, pkg, e.message ?: "protocolo no soportado")
        } catch (e: ProtocolException) {
            lost(gen, pkg, pid, link, "protocol: ${e.message}")
        } catch (e: IOException) {
            lost(gen, pkg, pid, link, "io: ${e.message}")
        } catch (e: Throwable) {
            fail(gen, pkg, "error: ${e.message}")
        } finally {
            runCatching { link?.close() }
            synchronized(lock) { if (links[pkg] === link) links.remove(pkg) }
        }
    }

    fun setCapturing(pkg: String, on: Boolean) {
        val l = synchronized(lock) { links[pkg] } ?: return
        val gen = synchronized(lock) { gens[pkg] } ?: return
        scope.launch {
            runCatching { l.send(if (on) Commands.start() else Commands.stop()) }.onSuccess {
                // Reanudar a mano borra el aviso y vuelve a armar el freno.
                if (on) synchronized(lock) { brakes[pkg] }?.rearm()
                update(gen, pkg) { cur ->
                    (cur ?: LiveSession(pkg, 0, 0, 0, on)).copy(capturing = on, notice = if (on) null else cur?.notice)
                }
            }
        }
    }

    fun pushFilters(pkg: String) {
        val l = synchronized(lock) { links[pkg] } ?: return
        scope.launch {
            val f = resolve(pkg).second
            runCatching { l.send(Commands.filters(f.include, f.exclude)) }
        }
    }

    /** Cancela y espera (acotado) a que cada grabador cierre su sesión. */
    suspend fun shutdown(timeoutMs: Long) {
        val js = synchronized(lock) { jobs.values.toList() }
        js.forEach { it.cancel() }
        withTimeoutOrNull(timeoutMs) { js.joinAll() }
    }
}
