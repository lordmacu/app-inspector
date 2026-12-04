package com.lordmacu.inspector.service

import com.lordmacu.inspector.PerfGate
import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Benchmark del relevo de hilos por mensaje del lector (opt-in: -Dinspector.perf=true). */
class SocketLinkPerfTest {
    private val n = 200_000

    @Test fun throughput() {
        PerfGate.require()
        val src = object : AgentSource {
            override fun send(frame: ByteArray) {}
            override fun messages(): Sequence<AgentMessage> = generateSequence(0) { it + 1 }.take(n).map { AgentMessage.Enter(it.toLong(), 1, 0, 1L, emptyList()) }
            override fun close() {}
        }
        var count = 0
        val t0 = System.nanoTime()
        runBlocking { SocketLink(src).messages().collect { count++ } }
        val s = (System.nanoTime() - t0) / 1e9
        println("PERF SocketLink: $count msgs en ${"%.2f".format(s)} s = ${"%.0f".format(count / s)} msgs/s")
        assertEquals(n, count)
    }
}
