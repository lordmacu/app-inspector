package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.Presets
import com.lordmacu.inspector.wire.TextFormat
import kotlin.concurrent.thread
import kotlin.system.exitProcess

object InspectorCtl {
    private const val USAGE =
        "uso: launch <pkg> [--trace] [--include <prefijo>]... | dump <pid> <segundos> [--include <prefijo>]... [--limits <n>] [--no-trace] [--pretty]"

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "launch" -> if (args.size >= 2) launch(args) else usage()
            "dump" -> if (args.size >= 3) dump(args) else usage()
            else -> usage()
        }
    }

    /** El agente no cumplió el protocolo de `dump` (p. ej. nunca mandó HELLO). */
    class DumpException(message: String) : RuntimeException(message)

    internal const val HELLO_TIMEOUT_MS = 10_000L

    /**
     * Cuerpo de `dump`: espera el HELLO (acotado por [helloTimeoutMs]; si no llega se cierra la fuente y se lanza
     * [DumpException]), manda filtros/límites/start y imprime durante [durationMs] por [out].
     */
    internal fun runDump(
        source: AgentSource, durationMs: Long, helloTimeoutMs: Long,
        include: List<String>, limits: Int?, out: (String) -> Unit,
        trace: Boolean = true, pretty: Boolean = false,
    ) {
        val gotFirst = java.util.concurrent.atomic.AtomicBoolean(false)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        // El temporizador arranca ANTES de esperar el HELLO: un agente mudo no puede colgar el comando.
        thread(isDaemon = true) {
            try { Thread.sleep(helloTimeoutMs) } catch (_: InterruptedException) { return@thread }
            if (!gotFirst.get()) { timedOut.set(true); source.close() }
        }
        thread(isDaemon = true) { Thread.sleep(durationMs); source.close() }
        // HELLO primero: CMD_LIMITS de 8 bytes tumbaría la conexión de un agente v1 (espera 4).
        val msgs = source.messages().iterator()
        val first = try { if (msgs.hasNext()) msgs.next() else null } catch (_: java.io.IOException) { null }
        gotFirst.set(true)
        if (first == null) {
            source.close()
            throw DumpException(
                if (timedOut.get()) "el agente no respondió (sin HELLO) en ${helloTimeoutMs / 1000.0} s"
                else "el agente cerró la conexión antes de enviar HELLO",
            )
        }
        val agentVersion = (first as? AgentMessage.Hello)?.version ?: 1
        source.send(Commands.filters(include, if (include.isEmpty()) Presets.APP_EXCLUDE else emptyList()))
        limits?.let { source.send(limitsFor(agentVersion, it)) }
        if (trace) source.send(Commands.start())
        val defs = HashMap<Long, AgentMessage.MethodDef>()
        val hookDefs = HashMap<Int, AgentMessage.HookDef>()
        val threads = HashMap<Int, String>()
        fun show(m: AgentMessage) {
            when (m) {
                is AgentMessage.MethodDef -> defs[m.key] = m
                is AgentMessage.ThreadName -> threads[m.tid] = m.name
                is AgentMessage.HookDef -> {
                    hookDefs[m.hookId] = m
                    if (!pretty) out("HOOK_DEF ${m.hookId} [${m.category}] ${m.name}")
                }
                else -> {}
            }
            val line = when {
                m is AgentMessage.Hook && pretty -> TextFormat.hookLine(m, hookDefs)
                // Formato estable que parsean tools/e2e-*.ps1: HOOK <-|-> nombre [hilo] obj=<hex> v1, v2
                m is AgentMessage.Hook -> TextFormat.escape(
                    "HOOK " + (if (m.phase == 0) "->" else "<-") + " " + (hookDefs[m.hookId]?.name ?: "#${m.hookId}") +
                        " [" + (threads[m.tid] ?: m.tid.toString()) + "] obj=" + java.lang.Long.toHexString(m.objId) + " " +
                        m.values.joinToString(", ") { TextFormat.value(it) },
                )
                else -> TextFormat.line(m, defs)
            }
            line?.let(out)
        }
        try {
            show(first)
            for (m in msgs) show(m)
        } catch (_: java.io.IOException) { // cierre por tiempo agotado
        }
        source.close()
    }

    /** CMD_LIMITS según la versión del agente: v2 lleva también `maxBytes`, v1 solo el tope de cadenas. */
    internal fun limitsFor(agentVersion: Int, maxStringBytes: Int): ByteArray =
        if (agentVersion >= 2) Commands.limits(maxStringBytes, Commands.DEFAULT_MAX_BYTES) else Commands.limitsV1(maxStringBytes)

    private fun usage(): Nothing { System.err.println(USAGE); exitProcess(2) }

    private fun launch(args: Array<String>) {
        var trace = false
        val include = mutableListOf<String>()
        var i = 2
        while (i < args.size) {
            when (args[i]) {
                "--trace" -> trace = true
                "--include" -> include += args.getOrNull(++i) ?: usage()
                else -> usage()
            }
            i++
        }
        DaemonClient().launch(args[1], trace, include)
            .onSuccess { println("ok $it") }
            .onFailure { println(it.message); exitProcess(1) }
    }

    private fun dump(args: Array<String>) {
        val pid = args[1].toIntOrNull() ?: usage()
        val seconds = args[2].toLongOrNull() ?: usage()
        val include = mutableListOf<String>()
        var limits: Int? = null
        var trace = true
        var pretty = false
        var i = 3
        while (i < args.size) {
            if (args[i] == "--no-trace") { trace = false; i++; continue } // sin START: solo ganchos (siempre activos)
            if (args[i] == "--pretty") { pretty = true; i++; continue } // ganchos como `[cat] nombre #obj valores`
            val v = args.getOrNull(i + 1) ?: usage()
            when (args[i]) {
                "--include" -> include += v
                "--limits" -> limits = v.toIntOrNull() ?: usage()
                else -> usage()
            }
            i += 2
        }
        val client = AgentClient(pid)
        client.connect()
        try {
            runDump(client, seconds * 1000, HELLO_TIMEOUT_MS, include, limits, ::println, trace, pretty)
        } catch (e: DumpException) {
            System.err.println(e.message)
            exitProcess(1)
        }
    }
}
