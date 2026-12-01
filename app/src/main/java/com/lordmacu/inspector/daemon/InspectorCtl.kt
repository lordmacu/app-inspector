package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.Presets
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue
import kotlin.concurrent.thread
import kotlin.system.exitProcess

object InspectorCtl {
    private const val USAGE =
        "uso: launch <pkg> [--trace] [--include <prefijo>]... | dump <pid> <segundos> [--include <prefijo>]... [--limits <n>] [--no-trace] [--bytes]"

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
        var full = false
        var i = 3
        while (i < args.size) {
            if (args[i] == "--no-trace") { trace = false; i++; continue } // sin START: solo ganchos (siempre activos)
            if (args[i] == "--bytes") { full = true; i++; continue } // BYTES completos (e2e de red)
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
        // --bytes: salida con buffer (las lineas de red son largas; un flush por linea frena al cliente y al agente).
        val out = if (full) java.io.PrintStream(java.io.BufferedOutputStream(java.io.FileOutputStream(java.io.FileDescriptor.out), 1 shl 20), false)
        else System.out
        try {
            for (m in client.messages()) {
                if (m is AgentMessage.MethodDef) defs[m.key] = m
                if (m is AgentMessage.ThreadName) threads[m.tid] = m.name
                if (m is AgentMessage.HookDef) {
                    hooks[m.hookId] = m
                    out.println("HOOK_DEF ${m.hookId} [${m.category}] ${m.name}")
                }
                if (m is AgentMessage.Dropped && full) out.println("DROPPED total=${m.total} trace=${m.trace} hooks=${m.hooks}")
                if (m is AgentMessage.Hook) {
                    val name = hooks[m.hookId]?.name ?: "#${m.hookId}"
                    val phase = if (m.phase == 0) "->" else "<-"
                    out.println("HOOK $phase $name [${threads[m.tid] ?: m.tid.toString()}] obj=${java.lang.Long.toHexString(m.objId)} " +
                        m.values.joinToString(", ") { if (full && it is WireValue.Bytes) fullBytes(it) else TextFormat.value(it) })
                }
                TextFormat.line(m, defs)?.let(out::println)
            }
        } catch (_: java.io.IOException) { // cierre por tiempo agotado
        }
        out.flush()
        client.close()
    }

    private const val HEX = "0123456789abcdef"

    /**
     * `bytes[N] n=K trunc=0|1 "<texto>"` (N = largo original, K = bytes recibidos): ASCII imprimible tal cual; barra,
     * comillas, CR, LF y TAB escapados; el resto como `\xHH`. Para que un e2e busque texto dentro del payload.
     */
    private fun fullBytes(v: WireValue.Bytes): String {
        val sb = StringBuilder("bytes[").append(v.totalLen).append("] n=").append(v.data.size)
            .append(" trunc=").append(if (v.truncated) 1 else 0).append(" \"")
        for (b in v.data) {
            val c = b.toInt() and 0xFF
            when (c) {
                '\\'.code -> sb.append("\\\\")
                '"'.code -> sb.append("\\\"")
                '\r'.code -> sb.append("\\r")
                '\n'.code -> sb.append("\\n")
                '\t'.code -> sb.append("\\t")
                in 0x20..0x7e -> sb.append(c.toChar())
                else -> sb.append("\\x").append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
        }
        return sb.append('"').toString()
    }
}
