package com.lordmacu.inspector.memory

import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.AllocSite
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryRepoTest {
    private class Mem : MemoryPersistence {
        val histos = ArrayList<HeapHisto>()
        val objs = ArrayList<AgentMessage.HeapObject>()
        val classesOfAllocs = ArrayList<String>()
        val texts = ArrayList<TextSearch>()
        val runs = ArrayList<AllocRun>()
        override fun saveHisto(sessionId: Long, h: HeapHisto): Long { histos += h; return histos.size.toLong() }
        override fun saveObject(sessionId: Long, o: AgentMessage.HeapObject): Long { objs += o; return objs.size.toLong() }
        override fun saveTextSearch(sessionId: Long, s: TextSearch): Long { texts += s; return texts.size.toLong() }
        override fun saveAllocRun(sessionId: Long, r: AllocRun): Long { runs += r; return runs.size.toLong() }
    }

    private val d = deob()
    private val store = Mem()
    private val sent = ArrayList<ByteArray>()

    private fun TestScope.repo(): Pair<MemoryRepo, AgentRpc> {
        val rpc = AgentRpc({ sent += it }, this, io = EmptyCoroutineContext)
        rpc.onMessage(AgentMessage.AgentCaps(0xFF))
        return MemoryRepo(rpc, store, 9, NameResolver.of(d), d, { 1000 }, EmptyCoroutineContext) to rpc
    }

    private fun req(i: Int) = ByteBuffer.wrap(sent[i], 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun sigIn(i: Int): String {
        val n = ByteBuffer.wrap(sent[i], 9, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return String(sent[i], 13, n)
    }

    private fun obj(req: Int, h: Long = 5, sig: String = "La/a;", fields: List<HeapField> = emptyList(), statics: Boolean = false) =
        AgentMessage.HeapObject(req, h, sig, 3, 24, null, 0, fields, statics)

    private fun st(req: Int, s: Int = 0, n: Long = 1) = AgentMessage.ReplyStatus(req, s, n, 7, "")

    @Test fun findTranslatesRealToObfuscated() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.find("com.example.app.util.Helper", 10, false) }
        runCurrent()
        assertEquals("La/a;", sigIn(0))
        rpc.onMessage(obj(req(0)))
        rpc.onMessage(st(req(0)))
        assertEquals(1, r.await().objects.size)
    }

    @Test fun resultsShowRealNames() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.histo() }
        runCurrent()
        rpc.onMessage(AgentMessage.HeapHistoResult(req(0), 5, 2, 40, listOf(HistoRow("La/a;", 2, 40))))
        val h = r.await()
        assertEquals("com.example.app.util.Helper", h.rows[0].classSig)
        assertEquals("La/a;", store.histos[0].rows[0].classSig)
        assertEquals(1L, h.id)
        assertEquals(1, store.histos.size)
        val o = async { repo.open(5, null) }
        runCurrent()
        rpc.onMessage(obj(req(1), fields = listOf(HeapField("a", "Ljava/lang/String;", WireValue.Str("x", false)), HeapField("g", "La/a;", WireValue.Obj("La/a;", 1)))))
        rpc.onMessage(st(req(1)))
        val got = o.await().value
        assertEquals("name", got.fields[0].name)
        assertEquals("com.example.app.util.Helper", (got.fields[1].value as WireValue.Obj).classSig)
        assertEquals("a", store.objs[0].fields[0].name)  // lo guardado va crudo
        assertEquals("La/a;", store.objs[0].classSig)
    }

    @Test fun inheritedFieldIsTranslatedAgainstItsOwner() = runTest {
        val dd = deob("com.x.Base -> b.B:\n    int lifecycle -> d\ncom.x.Sub -> s.S:\n")
        val rpc = AgentRpc({ sent += it }, this, io = EmptyCoroutineContext).also { it.onMessage(AgentMessage.AgentCaps(0xFF)) }
        val repo = MemoryRepo(rpc, store, 9, NameResolver.of(dd), dd, { 1000 }, EmptyCoroutineContext)
        val o = async { repo.open(5, null) }
        runCurrent()
        rpc.onMessage(obj(req(0), sig = "Ls/S;", fields = listOf(
            HeapField("d", "I", WireValue.IntV(1), owner = "Lb/B;"), HeapField("d", "I", WireValue.IntV(2)))))
        rpc.onMessage(st(req(0)))
        val f = o.await().value.fields
        assertEquals("lifecycle", f[0].name)
        assertEquals("com.x.Base", f[0].owner)  // Task E: Clase.campo real depende del dueño traducido
        assertEquals(null, f[1].owner)
        assertEquals("d", f[1].name)  // agente viejo (sin dueño): se traduce contra la clase real, como antes
    }

    @Test fun arrayDescriptorsGoBackToObfuscated() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.find("[Lcom.example.app.util.Helper", 10, false) }
        runCurrent()
        assertEquals("[La/a;", sigIn(0))
        rpc.onMessage(st(req(0), 0, 0))
        r.await()
        val r2 = async { repo.find("[Ljava.lang.String", 10, false) }
        runCurrent()
        assertEquals("[Ljava/lang/String;", sigIn(1))
        rpc.onMessage(st(req(1), 0, 0))
        r2.await()
        val r3 = async { repo.find("[[I", 10, false) }
        runCurrent()
        assertEquals("[[I", sigIn(2))
        rpc.onMessage(st(req(2), 0, 0))
        r3.await()
    }

    @Test fun defaultPackageClassIsNotADescriptor() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.find("Logger", 10, false) }
        runCurrent()
        assertEquals("LLogger;", sigIn(0))
        rpc.onMessage(st(req(0), 0, 0)); r.await()
        val r2 = async { repo.find("[LLogger;", 10, false) }
        runCurrent()
        assertEquals("[LLogger;", sigIn(1))
        rpc.onMessage(st(req(1), 0, 0)); r2.await()
    }

    @Test fun excerptRangeUsesPositionField() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.searchText("fx", false, true, setOf(TextTarget.STRING)) }
        runCurrent()
        val o = AgentMessage.HeapObject(
            req(0), 8, "Ljava/lang/String;", 1, 24, null, 10,
            listOf(HeapField("(texto)", "Ljava/lang/String;", WireValue.Str("ab FX cd", false)), HeapField("(posición)", "I", WireValue.IntV(13))),
        )
        rpc.onMessage(o); rpc.onMessage(AgentMessage.HeapRefs(req(0), 0, emptyList())); rpc.onMessage(st(req(0), 0, 1))
        val h = r.await().hits.single()
        assertEquals(3 to 5, h.start to h.end)
        assertEquals(true, h.cutBefore)
    }

    private suspend fun TestScope.bytesHit(data: ByteArray, pos: Int, enc: String, largo: Int, from: Int = 0): com.lordmacu.inspector.ui.bubble.TextHit {
        val (repo, rpc) = repo()
        val r = async { repo.searchText("fx", false, true, setOf(TextTarget.BYTES)) }
        runCurrent()
        val o = AgentMessage.HeapObject(
            req(0), 8, "[B", 1, 24, 100, from,
            listOf(
                HeapField("(bytes)", "[B", WireValue.Bytes(data, false, data.size.toLong())), HeapField("(posición)", "I", WireValue.IntV(pos)),
                HeapField("(codificación)", "Ljava/lang/String;", WireValue.Str(enc, false)), HeapField("(largo)", "I", WireValue.IntV(largo)),
            ),
        )
        rpc.onMessage(o); rpc.onMessage(AgentMessage.HeapRefs(req(0), 5, emptyList())); rpc.onMessage(st(req(0), 0, 1))
        return r.await().hits.single()
    }

    @Test fun bytesExcerptMarksUtf8AfterNonAsciiBytes() = runTest {
        val h = bytesHit("ñ ab fx cd".toByteArray(), 6, "utf8", 2)  // "ñ" ocupa 2 bytes
        assertEquals(5 to 7, h.start to h.end)
        assertEquals(true, h.retainersPartial)
    }

    @Test fun bytesExcerptMarksUtf16Match() = runTest {
        val data = byteArrayOf(0) + "ab fx".toByteArray(Charsets.UTF_16LE)  // el 0 inicial desalinea
        val h = bytesHit(data, 7, "utf16le", 4)
        assertEquals("ab fx", h.text)
        assertEquals(3 to 5, h.start to h.end)
        val be = bytesHit("ab fx".toByteArray(Charsets.UTF_16BE), 6, "utf16be", 4)
        assertEquals(3 to 5, be.start to be.end)
    }

    @Test fun openPersistsObject() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.open(5, null) }
        runCurrent()
        rpc.onMessage(obj(req(0)))
        rpc.onMessage(st(req(0)))
        r.await()
        assertEquals(listOf(5L), store.objs.map { it.handle })
        assertEquals(false, store.objs[0].statics)
    }

    @Test fun staticsTranslatesClassAndPersistsKind1() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.statics("Lcom/example/app/util/Helper;") }
        runCurrent()
        assertEquals("La/a;", sigIn(0))
        rpc.onMessage(obj(req(0), 1L shl 62, statics = true))
        rpc.onMessage(st(req(0)))
        assertEquals(true, r.await().objects.single().statics)
        assertEquals(true, store.objs.single().statics)
    }

    @Test fun searchTextPersistsHitsAndRetainers() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.searchText("fx", false, true, setOf(TextTarget.STRING, TextTarget.BYTES)) }
        runCurrent()
        rpc.onMessage(obj(req(0), 8, "Ljava/lang/String;", listOf(HeapField("(texto)", "Ljava/lang/String;", WireValue.Str("ab FX cd", false)))))
        rpc.onMessage(AgentMessage.HeapRefs(req(0), 0, listOf(HeapRef(0, 9, "La/a;", 1, "a"))))
        rpc.onMessage(st(req(0), 0, 1))
        val s = r.await()
        assertEquals("name", s.hits.single().retainers.single().via)
        assertEquals("com.example.app.util.Helper", s.hits.single().retainers.single().classSig)
        assertEquals(3 to 5, s.hits.single().start to s.hits.single().end)
        assertEquals(1, store.texts.size)
        assertEquals("La/a;", store.texts[0].hits.single().retainers.single().classSig)  // crudo en la base
        assertEquals(1L, s.id)
    }

    @Test fun allocPersistsRun() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.alloc(1, 5, emptyFlow()) }
        runCurrent()
        rpc.onMessage(st(req(0), 0, 0))
        rpc.onMessage(
            AgentMessage.AllocStats(
                req(0), 0, 9, 10, 3, 30, 1, 0, listOf(HistoRow("La/a;", 1, 10)),
                listOf(AllocSite("La/a;", 1, 10, listOf(AllocFrame("La/a;", "b", 1)))),
            ),
        )
        val run = r.await()
        assertEquals(1, store.runs.size)
        assertEquals("La/a;", store.runs[0].classes[0].classSig)
        assertEquals("com.example.app.util.Helper", run.classes[0].classSig)
        assertTrue(run.sites[0].frames.isNotEmpty())
    }

    @Test fun allocFramesWithoutLineRetraceByPc() = runTest {
        val (repo, rpc) = repo()
        val r = async { repo.alloc(1, 5, emptyFlow()) }
        runCurrent()
        rpc.onMessage(st(req(0), 0, 0))
        rpc.onMessage(
            AgentMessage.AllocStats(
                req(0), 0, 9, 10, 3, 30, 1, 0, listOf(HistoRow("La/a;", 1, 10)),
                listOf(AllocSite("La/a;", 1, 10, listOf(AllocFrame("La/a;", "b", 0, 6)))),
            ),
        )
        val f = r.await().sites[0].frames
        assertEquals(listOf("com.example.app.util.Helper" to 62), f.map { it.cls to it.line })
    }
}
