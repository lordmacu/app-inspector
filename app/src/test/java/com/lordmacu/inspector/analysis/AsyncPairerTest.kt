package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AsyncPairerTest {
    private val names = listOf(
        "async.msg.post", "async.msg.run", "async.exec.post", "async.exec.run", "async.exec.done",
        "async.thread.start", "async.thread.begin", "async.thread.end",
    )
    private val defs = names.mapIndexed { i, n -> n to HookDef(i + 1, "async", n) }.toMap()
    private val p = AsyncPairer()

    private fun h(name: String, tid: Int, ts: Long, phase: Int = 0, hash: Int? = null, obj: Long = 0): List<AsyncEdge> {
        val d = defs.getValue(name)
        return p.feed(d, Hook(ts, tid, d.hookId, phase, obj, if (hash == null) emptyList() else listOf(WireValue.Obj("Lx;", hash))))
    }

    @Test fun msgPostThenRun() {
        h("async.msg.post", 1, 10, hash = 7)
        assertEquals(emptyList<AsyncEdge>(), h("async.msg.run", 2, 20, hash = 7))
        assertEquals(listOf(AsyncEdge("msg", 7, 1, 10, 2, 20, 30)), h("async.msg.run", 2, 30, phase = 1, obj = 99))
    }

    @Test fun recycledMessagePairsNextRun() {
        h("async.msg.post", 1, 10, hash = 7); h("async.msg.run", 2, 20, hash = 7)
        val a = h("async.msg.run", 2, 25, phase = 1)
        h("async.msg.post", 3, 30, hash = 7); h("async.msg.run", 4, 40, hash = 7)
        val b = h("async.msg.run", 4, 45, phase = 1)
        assertEquals(AsyncEdge("msg", 7, 1, 10, 2, 20, 25), a.single())
        assertEquals(AsyncEdge("msg", 7, 3, 30, 4, 40, 45), b.single())
    }

    @Test fun execRunAndDone() {
        h("async.exec.post", 1, 5, hash = 3); h("async.exec.run", 6, 8, hash = 3)
        assertEquals(AsyncEdge("exec", 3, 1, 5, 6, 8, 12), h("async.exec.done", 6, 12, hash = 3).single())
    }

    @Test fun threadStartBeginEnd() {
        h("async.thread.start", 1, 5, hash = 55)
        h("async.thread.begin", 8, 7, obj = 55)
        assertEquals(AsyncEdge("thread", 55, 1, 5, 8, 7, 90), h("async.thread.end", 8, 90, obj = 55).single())
    }

    @Test fun runWithoutPostIgnoredButReturnStillMatchesStack() {
        h("async.msg.post", 1, 1, hash = 1); h("async.msg.run", 2, 2, hash = 1)   // externo con post
        h("async.msg.run", 2, 3, hash = 99)                                        // anidado sin post
        assertEquals(emptyList<AsyncEdge>(), h("async.msg.run", 2, 4, phase = 1))  // cierra el anidado: nada
        assertEquals(AsyncEdge("msg", 1, 1, 1, 2, 2, 5), h("async.msg.run", 2, 5, phase = 1).single())
    }

    @Test fun missingReturnFlushedOpen() {
        h("async.msg.post", 1, 1, hash = 1); h("async.msg.run", 2, 2, hash = 1)
        assertNull(p.flush().single().runEnd)
        assertEquals(emptyList<AsyncEdge>(), p.flush())
    }

    @Test fun runBeforePostTimestampDoesNotPair() {  // desorden de reloj: no se inventa
        h("async.exec.post", 1, 50, hash = 3)
        h("async.exec.run", 6, 40, hash = 3)
        assertEquals(emptyList<AsyncEdge>(), h("async.exec.done", 6, 45))
    }

    @Test fun pendingPostsAreBounded() {
        for (i in 0 until 100) h("async.msg.post", 1, i.toLong(), hash = 5)
        h("async.msg.run", 2, 1000, hash = 5)
        // la más antigua que sobrevive es la 84 (se guardan 16)
        assertEquals(84L, h("async.msg.run", 2, 1001, phase = 1).single().postTs)
    }
}
