package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Exit
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallTreeBuilderTest {
    private val ms = 1_000_000L
    private fun en(ts: Long, d: Int, k: Long, tid: Int = 1) = Enter(ts * ms, tid, d, k, emptyList())
    private fun ex(ts: Long, d: Int, k: Long, tid: Int = 1, threw: Boolean = false) = Exit(ts * ms, tid, d, k, threw, WireValue.Void)
    @Test fun selfAndTotalSimple() {
        val p = run(msgs = arrayOf(en(0, 0, 1), en(1, 1, 2), ex(5, 1, 2), ex(10, 0, 1)))
        assertEquals(10 * ms, p.methods[1]!!.totalNs); assertEquals(6 * ms, p.methods[1]!!.selfNs)
        assertEquals(4 * ms, p.methods[2]!!.selfNs)
        assertEquals(2, p.nodes.size)
        assertTrue(p.nodes.none { it.open })
    }

    private fun run(b: CallTreeBuilder = CallTreeBuilder(), msgs: Array<com.lordmacu.inspector.wire.AgentMessage>): Profile {
        msgs.forEachIndexed { i, e -> b.feed(i.toLong(), e) }
        return b.finish()
    }

    @Test fun recursionNotDoubleCounted() {
        // A(0..10) llama A(2..6): total de A = 10 (no 14), propio = 10 (6 + 4), 2 llamadas
        val p = run(msgs = arrayOf(en(0, 0, 1), en(2, 1, 1), ex(6, 1, 1), ex(10, 0, 1)))
        val a = p.methods[1]!!
        assertEquals(2, a.calls); assertEquals(10 * ms, a.totalNs); assertEquals(10 * ms, a.selfNs)
        assertEquals(10 * ms, a.maxNs)
    }

    @Test fun lostExitResyncByDepth() {
        // A d0, B d1 (Exit perdido), C d1 → B se cierra en el ts de C y queda marcado
        val p = run(msgs = arrayOf(en(0, 0, 1), en(1, 1, 2), en(4, 1, 3), ex(6, 1, 3), ex(8, 0, 1)))
        assertEquals(3 * ms, p.methods[2]!!.totalNs)
        val b = p.nodes.first { it.key == 2L }
        assertTrue(b.open)
        assertTrue(!p.nodes.first { it.key == 3L }.open)
        assertEquals(8 * ms, p.methods[1]!!.totalNs)
    }

    @Test fun lostExitOfDeeperFramesOnExit() {
        // Exit de A (d0) con B (d1) todavía abierto: B se cierra con ese ts
        val p = run(msgs = arrayOf(en(0, 0, 1), en(1, 1, 2), ex(5, 0, 1)))
        assertEquals(4 * ms, p.methods[2]!!.totalNs); assertTrue(p.nodes.first { it.key == 2L }.open)
    }

    @Test fun strayExitIgnored() {
        val p = run(msgs = arrayOf(ex(1, 3, 9), en(2, 0, 1), ex(4, 0, 1)))
        assertNull(p.methods[9L]); assertEquals(2 * ms, p.methods[1]!!.totalNs)
    }

    @Test fun openFramesClosedAtEnd() {
        val p = run(msgs = arrayOf(en(0, 0, 1), en(2, 1, 2), ex(3, 1, 2), en(4, 1, 3)))
        // último ts del hilo = 4: A = 4 ms, C = 0, ambos abiertos
        assertEquals(4 * ms, p.methods[1]!!.totalNs)
        assertTrue(p.nodes.first { it.key == 1L }.open); assertTrue(p.nodes.first { it.key == 3L }.open)
        assertTrue(!p.nodes.first { it.key == 2L }.open)
    }

    @Test fun threadsSeparate() {
        // hilos intercalados: cada uno con su pila
        val p = run(msgs = arrayOf(en(0, 0, 1, 1), en(1, 0, 2, 2), en(2, 1, 3, 1), ex(3, 1, 3, 1), ex(9, 0, 2, 2), ex(10, 0, 1, 1)))
        assertEquals(10 * ms, p.methods[1]!!.totalNs); assertEquals(8 * ms, p.methods[2]!!.totalNs)
        assertEquals(1 * ms, p.methods[3]!!.totalNs); assertEquals(9 * ms, p.methods[1]!!.selfNs)
        assertEquals(setOf(1, 2), p.nodes.map { it.tid }.toSet())
    }

    @Test fun nodeCapGoesToOthers() {
        val b = CallTreeBuilder(maxNodes = 2)
        val p = run(b, arrayOf(en(0, 0, 1), en(1, 1, 2), en(2, 2, 3), ex(3, 2, 3), en(4, 2, 4), ex(5, 2, 4), ex(6, 1, 2), ex(7, 0, 1)))
        val o = p.othersNode.also { assertNotNull(it) }!!
        assertEquals(2, p.nodes.count { it.id != o }); assertEquals(2L, p.nodes[o].calls)
        assertEquals(1 * ms, p.methods[3]!!.totalNs)  // los tiempos por método no se pierden
    }

    @Test fun threwExitCounted() {
        val p = run(msgs = arrayOf(en(0, 0, 1), ex(2, 0, 1, threw = true)))
        assertEquals(1, p.methods[1]!!.threw)
    }

    @Test fun framesKeptOnlyWhenLong() {
        val p = run(CallTreeBuilder(frameMinNs = 5 * ms, maxFrames = 1), arrayOf(en(0, 0, 1), ex(1, 0, 1), en(2, 0, 2), ex(9, 0, 2), en(10, 0, 3), ex(20, 0, 3)))
        assertEquals(1, p.frames.size); assertEquals(1, p.framesDropped)
    }

    @Test fun millionEventsStayLinear() {
        val b = CallTreeBuilder()
        val t0 = System.nanoTime()
        for (i in 0 until 500_000) { b.feed(0, en(i.toLong(), 0, (i % 50).toLong())); b.feed(0, ex(i.toLong(), 0, (i % 50).toLong())) }
        b.finish()
        assertTrue(System.nanoTime() - t0 < 10_000_000_000L)
    }

    @Test fun mutualRecursionCountsOutermostOnly() {
        // A(0..20) -> B(2..18) -> A(4..10): total A = 20, total B = 16
        val p = run(msgs = arrayOf(en(0, 0, 1), en(2, 1, 2), en(4, 2, 1), ex(10, 2, 1), ex(18, 1, 2), ex(20, 0, 1)))
        assertEquals(20 * ms, p.methods[1]!!.totalNs); assertEquals(16 * ms, p.methods[2]!!.totalNs)
        assertEquals(20 * ms, p.methods[1]!!.selfNs + p.methods[2]!!.selfNs)
    }

    @Test fun exceptionUnwindMultiLevelWithThrewExits() {
        // C lanza; C y B salen con threw; A lo captura y sale normal
        val p = run(msgs = arrayOf(en(0, 0, 1), en(1, 1, 2), en(2, 2, 3), ex(3, 2, 3, threw = true), ex(4, 1, 2, threw = true), ex(10, 0, 1)))
        assertEquals(1, p.methods[3]!!.threw); assertEquals(1, p.methods[2]!!.threw); assertEquals(0, p.methods[1]!!.threw)
        assertEquals(10 * ms, p.methods[1]!!.totalNs); assertTrue(p.nodes.none { it.open })
    }

    @Test fun unwindWithoutIntermediateExitsResyncs() {
        val p = run(msgs = arrayOf(en(0, 0, 1), en(1, 1, 2), en(2, 2, 3), ex(9, 0, 1)))
        assertEquals(7 * ms, p.methods[3]!!.totalNs); assertEquals(8 * ms, p.methods[2]!!.totalNs); assertEquals(9 * ms, p.methods[1]!!.totalNs)
    }

    @Test fun finishWithEndTsClosesBlockedFrames() {
        val b = CallTreeBuilder()
        b.feed(0, en(0, 0, 1)); b.feed(1, en(1, 1, 2))
        assertEquals(100 * ms, b.finish(100 * ms).methods[1]!!.totalNs)
    }

    @Test fun nestedOthersTotalNotDoubleCounted() {
        val p = run(CallTreeBuilder(maxNodes = 1), arrayOf(en(0, 0, 1), en(1, 1, 2), en(2, 2, 3), ex(3, 2, 3), ex(5, 1, 2), ex(10, 0, 1)))
        assertEquals(4 * ms, p.nodes[p.othersNode!!].totalNs)  // solo la más externa dentro de "otros" (B: 1..5)
    }

    @Test fun onlyMainThreadFramesKeptWhenAsked() {
        val b = CallTreeBuilder(frameMinNs = 1 * ms, maxFrames = 2, mainTid = 1)
        for (i in 0 until 50) { b.feed(0, en(i * 10L, 0, 9, tid = 2)); b.feed(0, ex(i * 10L + 5, 0, 9, tid = 2)) }
        b.feed(0, en(1000, 0, 7, tid = 1)); b.feed(0, ex(1020, 0, 7, tid = 1))
        val p = b.finish()
        assertEquals(listOf(7L), p.frames.map { it.key }); assertEquals(0, p.framesDropped)
    }

    @Test fun millionEventsDeepStackBoundedMemory() {
        val rt = Runtime.getRuntime()
        System.gc(); val before = rt.totalMemory() - rt.freeMemory()
        val b = CallTreeBuilder()
        val t0 = System.nanoTime()
        var ts = 0L
        repeat(100) { r ->  // 100 ciclos de bajar 2 500 niveles y subir: 1M de eventos con pila profunda
            for (d in 0 until 2_500) b.feed(0, Enter(ts++, 1, d, (d % 40).toLong() + r % 3, emptyList()))
            for (d in 2_499 downTo 0) b.feed(0, Exit(ts++, 1, d, (d % 40).toLong() + r % 3, false, WireValue.Void))
        }
        val p = b.finish()
        System.gc(); val after = rt.totalMemory() - rt.freeMemory()
        assertTrue(p.nodes.size <= 50_001)
        assertTrue("memoria ${(after - before) / 1_000_000} MB", after - before < 300_000_000)
        assertTrue("tiempo ${(System.nanoTime() - t0) / 1_000_000} ms", System.nanoTime() - t0 < 20_000_000_000L)
    }
}
