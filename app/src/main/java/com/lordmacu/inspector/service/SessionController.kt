package com.lordmacu.inspector.service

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
    private val daemonLaunch: (String, Boolean, List<String>) -> Result<Int>,
    private val connect: (Int) -> AgentLink,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newBrake: () -> AutoBrake = { AutoBrake() },
) {
    private val lock = Any()
    private val gens = HashMap<String, Int>()
    private val jobs = HashMap<String, Job>()
    private val links = HashMap<String, AgentLink>()
    private val versions = HashMap<String, String>()
    private val brakes = HashMap<String, AutoBrake>()
    private val _live = MutableStateFlow<Map<String, LiveSession>>(emptyMap())
    val live: StateFlow<Map<String, LiveSession>> = _live

    private fun update(gen: Int, pkg: String, f: (LiveSession?) -> LiveSession) = synchronized(lock) {
        if (gens[pkg] == gen) _live.update { it + (pkg to f(it[pkg])) }
    }

    private fun fail(gen: Int, pkg: String, msg: String) = update(gen, pkg) {
        (it ?: LiveSession(pkg, 0, 0, 0, false)).copy(state = SessionState.FAILED, error = msg)
    }

    /** Una sesión por lanzamiento; relanzar la misma app cierra la anterior. */
    fun launch(pkg: String, traceFromStart: Boolean) {
        val job: Job
        synchronized(lock) {
            val gen = (gens[pkg] ?: 0) + 1
            gens[pkg] = gen
            val prev = jobs[pkg]
            _live.update { it + (pkg to LiveSession(pkg, 0, 0, 0, traceFromStart, SessionState.STARTING)) }
            job = scope.launch(start = CoroutineStart.LAZY) { run(gen, pkg, traceFromStart, prev) }
            jobs[pkg] = job
        }
        job.start()
    }

    private suspend fun run(gen: Int, pkg: String, trace: Boolean, prev: Job?) {
        var link: AgentLink? = null
        try {
            prev?.cancelAndJoin()
            val (version, filters) = resolve(pkg)
            synchronized(lock) { versions[pkg] = version }
            val pid = daemonLaunch(pkg, trace, filters.include).getOrElse { throw LaunchFailure("daemon: ${it.message}") }
            val l = try { connect(pid) } catch (e: IOException) { throw LaunchFailure("connect: ${e.message}") }
            link = l
            synchronized(lock) { links[pkg] = l }
            l.send(Commands.filters(filters.include, filters.exclude))
            if (trace) l.send(Commands.start())
            update(gen, pkg) { (it ?: LiveSession(pkg, 0, 0, 0, trace)).copy(state = SessionState.RECORDING) }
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: LaunchFailure) {
            fail(gen, pkg, e.message ?: "launch")
        } catch (e: ProtocolException) {
            fail(gen, pkg, "protocol: ${e.message}")
        } catch (e: IOException) {
            fail(gen, pkg, "io: ${e.message}")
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
