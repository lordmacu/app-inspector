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
        "uso: launch <pkg> [--trace] [--include <prefijo>]... | dump <pid> <segundos> [--include <prefijo>]... [--limits <n>] [--no-trace]"

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "launch" -> if (args.size >= 2) launch(args) else usage()
            "dump" -> if (args.size >= 3) dump(args) else usage()
            else -> usage()
        }
    }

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
        var i = 3
        while (i < args.size) {
            if (args[i] == "--no-trace") { trace = false; i++; continue } // sin START: solo ganchos (siempre activos)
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
        client.send(Commands.filters(include, if (include.isEmpty()) Presets.APP_EXCLUDE else emptyList()))
        limits?.let { client.send(Commands.limits(it)) }
        if (trace) client.send(Commands.start())
        thread(isDaemon = true) { Thread.sleep(seconds * 1000); client.close() }
        val defs = HashMap<Long, AgentMessage.MethodDef>()
        val hooks = HashMap<Int, AgentMessage.HookDef>()
        val threads = HashMap<Int, String>()
        try {
            for (m in client.messages()) {
                if (m is AgentMessage.MethodDef) defs[m.key] = m
                if (m is AgentMessage.ThreadName) threads[m.tid] = m.name
                if (m is AgentMessage.HookDef) {
                    hooks[m.hookId] = m
                    println("HOOK_DEF ${m.hookId} [${m.category}] ${m.name}")
                }
                if (m is AgentMessage.Hook) {
                    val name = hooks[m.hookId]?.name ?: "#${m.hookId}"
                    val phase = if (m.phase == 0) "->" else "<-"
                    println("HOOK $phase $name [${threads[m.tid] ?: m.tid.toString()}] obj=${java.lang.Long.toHexString(m.objId)} " +
                        m.values.joinToString(", ") { TextFormat.value(it) })
                }
                TextFormat.line(m, defs)?.let(::println)
            }
        } catch (_: java.io.IOException) { // cierre por tiempo agotado
        }
        client.close()
    }
}
