package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AsyncPairerTest {
    private val names = listOf(
        "async.msg.post", "async.msg.run", "async.exec.post", "async.exec.run", "async.exec.done",
        "async.thread.start", "async.thread.begin", "async.thread.end",
    )
    private val defs = names.mapIndexed { i, n -> n to HookDef(i + 1, "async", n) }.toMap()
    private val p = AsyncPairer()
    private val out = ArrayList<AsyncEdge>()

    /** Alimenta (el emparejador reordena por ts: los pares salen al vaciar). */
    private fun h(name: String, tid: Int, ts: Long, phase: Int = 0, hash: Int? = null, obj: Long = 0) {
        val d = defs.getValue(name)
        out += p.feed(d, Hook(ts, tid, d.hookId, phase, obj, if (hash == null) emptyList() else listOf(WireValue.Obj("Lx;", hash))))
    }
    private fun all(): List<AsyncEdge> { out += p.finish(); return out.sortedBy { it.runStart } }
    private val s = 1_000_000_000L

    @Test fun msgPostThenRun() {
        h("async.msg.post", 1, 10, hash = 7); h("async.msg.run", 2, 20, hash = 7); h("async.msg.run", 2, 30, phase = 1, obj = 99)
        assertEquals(listOf(AsyncEdge("msg", 7, 1, 10, 2, 20, 30)), all())
    }

    @Test fun recycledMessagePairsNextRun() {
        h("async.msg.post", 1, 10, hash = 7); h("async.msg.run", 2, 20, hash = 7); h("async.msg.run", 2, 25, phase = 1)
        h("async.msg.post", 3, 30, hash = 7); h("async.msg.run", 4, 40, hash = 7); h("async.msg.run", 4, 45, phase = 1)
        assertEquals(listOf(AsyncEdge("msg", 7, 1, 10, 2, 20, 25), AsyncEdge("msg", 7, 3, 30, 4, 40, 45)), all())
    }

    @Test fun invertedSeqWithCorrectTsStillPairs() {
        // el run llega ANTES que su post en seq (otro hilo drenó antes), pero con ts correcto
        h("async.msg.run", 2, 20, hash = 7); h("async.msg.post", 1, 10, hash = 7); h("async.msg.run", 2, 30, phase = 1)
        assertEquals(listOf(AsyncEdge("msg", 7, 1, 10, 2, 20, 30)), all())
    }

    @Test fun msgKeepsOnlyLatestPost() {  // post cancelado (removeMessages) no contamina el siguiente
        h("async.msg.post", 1, 10, hash = 7); h("async.msg.post", 3, 50, hash = 7)
        h("async.msg.run", 2, 60, hash = 7); h("async.msg.run", 2, 70, phase = 1)
        assertEquals(50L, all().single().postTs)
    }

    @Test fun execIsFifoAndDropsStalePosts() {
        h("async.exec.post", 1, 0, hash = 3); h("async.exec.post", 1, 40 * s, hash = 3)  // el primero tiene > 30 s
        h("async.exec.run", 6, 41 * s, hash = 3); h("async.exec.done", 6, 42 * s)
        assertEquals(40 * s, all().single().postTs)
    }

    @Test fun execRunAndDone() {
        h("async.exec.post", 1, 5, hash = 3); h("async.exec.run", 6, 8, hash = 3); h("async.exec.done", 6, 12, hash = 3)
        assertEquals(listOf(AsyncEdge("exec", 3, 1, 5, 6, 8, 12)), all())
    }

    @Test fun overwrittenExecRunIsEmittedOpen() {
        h("async.exec.run", 6, 8, hash = 3); h("async.exec.run", 6, 20, hash = 4); h("async.exec.done", 6, 30)
        assertEquals(listOf(null, 30L), all().map { it.runEnd })
    }

    @Test fun threadStartBeginEnd() {
        h("async.thread.start", 1, 5, hash = 55); h("async.thread.begin", 8, 7, obj = 55); h("async.thread.end", 8, 90, obj = 55)
        assertEquals(listOf(AsyncEdge("thread", 55, 1, 5, 8, 7, 90)), all())
    }

    @Test fun runWithoutPostIsEmittedWithUnknownPoster() {
        h("async.msg.run", 2, 3, hash = 99); h("async.msg.run", 2, 4, phase = 1)
        assertEquals(listOf(AsyncEdge("msg", 99, -1, 3, 2, 3, 4)), all())
    }

    @Test fun nestedMsgRunsCloseByStack() {
        h("async.msg.post", 1, 1, hash = 1); h("async.msg.run", 2, 2, hash = 1)   // externo con post
        h("async.msg.run", 2, 3, hash = 99)                                        // anidado sin post
        h("async.msg.run", 2, 4, phase = 1); h("async.msg.run", 2, 5, phase = 1)
        assertEquals(listOf(AsyncEdge("msg", 1, 1, 1, 2, 2, 5), AsyncEdge("msg", 99, -1, 3, 2, 3, 4)), all())
    }

    @Test fun missingReturnFlushedOpen() {
        h("async.msg.post", 1, 1, hash = 1); h("async.msg.run", 2, 2, hash = 1)
        assertNull(all().single().runEnd)
        assertEquals(emptyList<AsyncEdge>(), p.finish())
    }

    @Test fun hashCollisionPairsFifoPerKey() {  // dos Runnables distintos con el mismo hash: por orden
        h("async.exec.post", 1, 1, hash = 9); h("async.exec.post", 2, 2, hash = 9)
        h("async.exec.run", 6, 3, hash = 9); h("async.exec.done", 6, 4)
        h("async.exec.run", 7, 5, hash = 9); h("async.exec.done", 7, 6)
        assertEquals(listOf(1, 2), all().map { it.postTid })
    }

    @Test fun overflowKeepsReturnsAligned() {
        for (i in 0 until AsyncPairer.MAX_OPEN + 5) h("async.msg.run", 2, 10L + i, hash = i)
        for (i in 0 until AsyncPairer.MAX_OPEN + 5) h("async.msg.run", 2, 1000L + i, phase = 1)
        val e = all()
        assertEquals(AsyncPairer.MAX_OPEN, e.size); assertTrue(e.all { it.runEnd != null })
    }

    @Test fun runBeforePostTimestampStaysUnpaired() {  // reloj invertido de verdad: no se inventa
        h("async.exec.post", 1, 50, hash = 3); h("async.exec.run", 6, 40, hash = 3); h("async.exec.done", 6, 45)
        assertEquals(-1, all().single().postTid)
    }

    @Test fun pendingPostsAreBoundedPerKey() {
        for (i in 0 until 100) h("async.exec.post", 1, i.toLong(), hash = 5)
        h("async.exec.run", 2, 1000, hash = 5); h("async.exec.done", 2, 1001)
        assertEquals(84L, all().single().postTs)
    }

    @Test fun drainEmitsOldPairsAndKeepsOpenRuns() {
        h("async.msg.post", 1, 10, hash = 7); h("async.msg.run", 2, 20, hash = 7); h("async.msg.run", 2, 30, phase = 1)
        h("async.msg.run", 3, 40, hash = 8)  // abierto
        assertEquals(emptyList<AsyncEdge>(), p.drain(30))  // dentro de la ventana de reorden: aún no
        out += p.drain(40 + AsyncPairer.REORDER_NS + 1)
        assertEquals(1, out.size); assertEquals(30L, out[0].runEnd)
        h("async.msg.run", 3, 50, phase = 1)  // la pila abierta sobrevivió al drain
        assertEquals(listOf(30L, 50L), all().map { it.runEnd })
    }

    @Test fun delayedMsgPostIsNotDroppedByAge() {
        h("async.msg.post", 1, 0, hash = 7); h("async.msg.run", 2, 40 * s, hash = 7); h("async.msg.run", 2, 41 * s, phase = 1)
        assertEquals(1, all().single().postTid)
    }
}
