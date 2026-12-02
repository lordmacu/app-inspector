package com.lordmacu.inspector.memory

import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.MemoryLimits
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.HistoRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class RepoMemorySourceTest {
    private val d = deob()
    private val sent = ArrayList<ByteArray>()
    private object NoStore : MemoryPersistence {
        override fun saveHisto(sessionId: Long, h: HeapHisto) = 1L
        override fun saveObject(sessionId: Long, o: AgentMessage.HeapObject) = 1L
        override fun saveTextSearch(sessionId: Long, s: TextSearch) = 1L
        override fun saveAllocRun(sessionId: Long, r: AllocRun) = 1L
    }

    private fun TestScope.src(): Pair<RepoMemorySource, AgentRpc> {
        val rpc = AgentRpc({ sent += it }, this, io = EmptyCoroutineContext)
        rpc.onMessage(AgentMessage.AgentCaps(0xFF))
        val repo = MemoryRepo(rpc, NoStore, 9, NameResolver.of(d), d, { 1000 }, EmptyCoroutineContext)
        return RepoMemorySource(repo, rpc) to rpc
    }

    private fun req(i: Int) = ByteBuffer.wrap(sent[i], 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun st(req: Int, s: Int = 0, n: Long = 1) = AgentMessage.ReplyStatus(req, s, n, 7, "")
    private fun obj(req: Int) = AgentMessage.HeapObject(req, 5, "La/a;", 3, 24, null, 0, emptyList(), false)

    @Test fun histogramAsksForAllClassesAndHasNoTotal() = runTest {
        val (s, rpc) = src()
        val r = async { s.histogram() }
        runCurrent()
        assertEquals(MemoryLimits.HISTO_TOP, ByteBuffer.wrap(sent[0], 9, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF)
        rpc.onMessage(AgentMessage.HeapHistoResult(req(0), 5, 336293, 40, listOf(HistoRow("La/a;", 2, 40))))
        val h = r.await()
        assertNull(h.total); assertFalse(h.truncated)  // el total de objetos no es "recortado: hay N"
        assertEquals("com.example.app.util.Helper", h.value.single().classSig)
    }

    @Test fun byHashFindsOneObjectOrNull() = runTest {
        val (s, rpc) = src()
        val r = async { s.byHash("com.example.app.util.Helper", 3) }
        runCurrent()
        rpc.onMessage(obj(req(0))); rpc.onMessage(st(req(0)))
        assertEquals("com.example.app.util.Helper", r.await().value!!.classSig)
        val none = async { s.byHash("com.example.app.util.Helper", 4) }
        runCurrent()
        rpc.onMessage(st(req(1), 0, 0))
        assertNull(none.await().value)
    }

    @Test fun openFieldPassesIndexAndFrom() = runTest {
        val (s, rpc) = src()
        val r = async { s.openField(5, 2, 100) }
        runCurrent()
        val b = ByteBuffer.wrap(sent[0], 9, 16).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(5L, b.long); assertEquals(2, b.int); assertEquals(100, b.int)
        rpc.onMessage(obj(req(0))); rpc.onMessage(st(req(0)))
        assertEquals(5L, r.await().value.handle)
    }
}
