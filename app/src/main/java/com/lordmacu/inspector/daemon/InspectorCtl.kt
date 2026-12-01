package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.Presets
import com.lordmacu.inspector.wire.TextFormat
import kotlin.concurrent.thread
import kotlin.system.exitProcess

object InspectorCtl {
    private const val USAGE =
        "uso: launch <pkg> [--trace] [--include <prefijo>]... | dump <pid> <segundos> [--include <prefijo>]... [--limits <n>]"

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "launch" -> if (args.size >= 2) launch(args) else usage()
            "dump" -> if (args.size >= 3) dump(args) else usage()
            else -> usage()
        }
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
        var i = 3
        while (i < args.size) {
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
        // HELLO primero: CMD_LIMITS de 8 bytes tumbaría la conexión de un agente v1 (espera 4).
        val msgs = client.messages().iterator()
        val first = try { if (msgs.hasNext()) msgs.next() else null } catch (_: java.io.IOException) { null }
        val agentVersion = (first as? AgentMessage.Hello)?.version ?: 1
        client.send(Commands.filters(include, if (include.isEmpty()) Presets.APP_EXCLUDE else emptyList()))
        limits?.let { client.send(limitsFor(agentVersion, it)) }
        client.send(Commands.start())
        thread(isDaemon = true) { Thread.sleep(seconds * 1000); client.close() }
        val defs = HashMap<Long, AgentMessage.MethodDef>()
        val hookDefs = HashMap<Int, AgentMessage.HookDef>()
        fun show(m: AgentMessage) {
            when (m) {
                is AgentMessage.MethodDef -> defs[m.key] = m
                is AgentMessage.HookDef -> hookDefs[m.hookId] = m
                else -> {}
            }
            val line = if (m is AgentMessage.Hook) TextFormat.hookLine(m, hookDefs) else TextFormat.line(m, defs)
            line?.let(::println)
        }
        try {
            first?.let(::show)
            for (m in msgs) show(m)
        } catch (_: java.io.IOException) { // cierre por tiempo agotado
        }
        client.close()
    }
}
