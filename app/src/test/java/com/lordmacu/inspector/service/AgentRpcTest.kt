package com.lordmacu.inspector.service

import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.DexHit
import com.lordmacu.inspector.wire.HookAddResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRpcTest {
    private class Fake(scope: TestScope, caps: Int = 0xFF) {
        val sent = ArrayList<ByteArray>()
        val rpc = AgentRpc({ sent += it }, scope, io = EmptyCoroutineContext).also { it.onMessage(AgentMessage.AgentCaps(caps)) }
        fun type(i: Int) = sent[i][4].toInt() and 0xFF
        fun req(i: Int) = ByteBuffer.wrap(sent[i], 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun obj(req: Int, h: Long) = AgentMessage.HeapObject(req, h, "La;", 1, 16, null, 0, emptyList())
    private fun refs(req: Int) = AgentMessage.HeapRefs(req, 0, emptyList())
    private fun status(req: Int, st: Int, count: Long = 0, msg: String = "") = AgentMessage.ReplyStatus(req, st, count, 5, msg)

    @Test fun reqIdsUniqueAndNonZero() = runTest {
        val f = Fake(this)
        (1..5).forEach { launch { runCatching { f.rpc.referrers(it.toLong()) } } }
        runCurrent()
        val ids = f.sent.indices.map { f.req(it) }
        assertEquals(5, ids.toSet().size)
        assertTrue(ids.none { it == 0 })
        f.rpc.onDisconnected()
    }

    @Test fun findCollectsObjectsUntilStatus() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.heapFind("La;", 10) }
        runCurrent()
        val id = f.req(0)
        assertEquals(0x87, f.type(0))
        assertTrue(f.rpc.onMessage(obj(id, 1)))
        assertTrue(f.rpc.onMessage(obj(id, 2)))
        assertTrue(f.rpc.onMessage(status(id, 0, 2)))
        val v = r.await()
        assertEquals(listOf(1L, 2L), v.objects.map { it.handle })
        assertEquals(2, v.total)
        assertFalse(v.truncated)
    }

    @Test fun truncatedFlagFromStatus5() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.heapFind("La;", 1) }
        runCurrent()
        f.rpc.onMessage(obj(f.req(0), 1))
        f.rpc.onMessage(status(f.req(0), 5, 40))
        val v = r.await()
        assertTrue(v.truncated)
        assertEquals(40, v.total)
    }

    @Test fun statusMapsToSpanishMessages() {
        assertEquals("La app está ocupada con otra consulta de memoria; reintenta en un momento", AgentRpc.statusMessage(1, ""))
        assertTrue(AgentRpc.statusMessage(3, "").startsWith("El objeto ya no existe (GC)"))
        assertEquals("Resultado recortado", AgentRpc.statusMessage(5, ""))
        assertEquals("Pedido inválido", AgentRpc.statusMessage(6, ""))
        assertEquals("índice fuera de rango", AgentRpc.statusMessage(6, "índice fuera de rango"))
        assertEquals("pide menos (max)", AgentRpc.statusMessage(5, "pide menos (max)"))
    }

    @Test fun statusFailureThrowsMemoryException() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.open(7, null) } }
        runCurrent()
        f.rpc.onMessage(status(f.req(0), 3))
        val e = r.await().exceptionOrNull() as MemoryException
        assertEquals(3, e.status)
        assertEquals("El objeto ya no existe (GC): fíjalo con pin o con call --pin (también se pierde si la app se reconectó)", e.message)
    }

    @Test fun timeoutGivesSpanishError() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.heapHisto() } }
        runCurrent()
        advanceTimeBy(60_001)
        val e = r.await().exceptionOrNull() as MemoryException
        assertEquals("El agente no respondió a tiempo", e.message)
        assertFalse(f.rpc.onMessage(status(f.req(0), 0)))  // el pedido ya no está pendiente
    }

    @Test fun disconnectFailsPending() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.heapHisto() } }
        runCurrent()
        f.rpc.onDisconnected()
        assertEquals("La app se desconectó", (r.await().exceptionOrNull() as MemoryException).message)
        try { f.rpc.heapHisto(); fail() } catch (e: MemoryException) { assertEquals("La app se desconectó", e.message) }
    }

    @Test fun unrelatedRepliesIgnored() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.referrers(1) }
        runCurrent()
        assertFalse(f.rpc.onMessage(AgentMessage.HooksResult(f.req(0) + 100, 0, listOf(HookAddResult(1, 0)))))
        assertFalse(f.rpc.onMessage(AgentMessage.Dropped(1)))
        f.rpc.onMessage(refs(f.req(0)))
        f.rpc.onMessage(status(f.req(0), 0))
        assertEquals(0, r.await().value.status)
    }

    @Test fun classesAssignableNeedsAgentCap() = runTest {
        val old = Fake(this, caps = 0xFF)  // sin el bit 4096: agente anterior
        try { old.rpc.classes(2, "a.B", false, 0, 10); fail("debía fallar") } catch (e: MemoryException) { assertTrue(e.message!!.contains("reinicia la app")) }
        assertTrue(old.sent.isEmpty())  // no se mandó nada: nada de esperar 60 s
        val cur = Fake(this, caps = 0xFF or 4096)
        val r = async { cur.rpc.classes(2, "a.B", false, 0, 10) }
        runCurrent()
        assertEquals(1, cur.sent.size)
        r.cancel()
    }

    @Test fun classesDeclaresNeedsAgentCap() = runTest {
        val old = Fake(this, caps = 0xFF or 4096)  // sin el bit 16384
        try { old.rpc.classes(3, "m", true, 0, 10); fail("debía fallar") } catch (e: MemoryException) { assertTrue(e.message!!.contains("reinicia la app")) }
        assertTrue(old.sent.isEmpty())
        val cur = Fake(this, caps = 0xFF or 16384)
        val r = async { cur.rpc.classes(3, "m", true, 0, 10) }
        runCurrent()
        assertEquals(1, cur.sent.size)
        r.cancel()
    }

    @Test fun classesAnnotatedNeedsAgentCap() = runTest {
        val old = Fake(this, caps = 0xFF or 4096)  // sin el bit 32768
        try { old.rpc.classes(4, "Firma", true, 0, 10); fail("debía fallar") } catch (e: MemoryException) { assertTrue(e.message!!.contains("reinicia la app")) }
        assertTrue(old.sent.isEmpty())
        val cur = Fake(this, caps = 0xFF or 32768)
        val r = async { cur.rpc.classes(4, "Firma", true, 0, 10) }
        runCurrent()
        assertEquals(1, cur.sent.size)
        r.cancel()
    }

    @Test fun classesAllNeedsAgentCap() = runTest {
        val old = Fake(this, caps = 0xFF or 4096)  // sin el bit 524288
        try { old.rpc.classes(5, "", true, 0, 10); fail("debía fallar") } catch (e: MemoryException) { assertTrue(e.message!!.contains("reinicia la app")) }
        assertTrue(old.sent.isEmpty())
        val cur = Fake(this, caps = 0xFF or 524288)
        val r = async { cur.rpc.classes(5, "", true, 0, 10) }
        runCurrent()
        assertEquals(1, cur.sent.size)
        r.cancel()
    }

    @Test fun classesCollectsStaticsViews() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.classes("La;") }
        runCurrent()
        assertEquals(0x87, f.type(0))
        f.rpc.onMessage(obj(f.req(0), 1L shl 62).copy(statics = true))
        f.rpc.onMessage(status(f.req(0), 0, 1))
        assertTrue(r.await().value.single().statics)
    }

    @Test fun textHitsPairedWithRefs() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.textSearch("fx".toByteArray(), 7, 1) }
        runCurrent()
        val id = f.req(0)
        listOf(obj(id, 1), refs(id), obj(id, 2), refs(id), status(id, 0, 2)).forEach { f.rpc.onMessage(it) }
        val v = r.await()
        assertEquals(listOf(1L, 2L), v.hits.map { it.obj.handle })
        assertEquals(2, v.total)
    }

    @Test fun textSearchCarriesAfterAndScannedTo() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.textSearch("fx".toByteArray(), 7, 1, after = 1000) }
        runCurrent()
        val id = f.req(0)
        f.rpc.onMessage(AgentMessage.ReplyStatus(id, 5, 0, 5, "tiempo agotado", 4000))
        val v = r.await()
        assertTrue(v.truncated)
        assertEquals(4000L, v.scannedTo)
        // el pedido llevaba after = 1000 (e8030000) en el campo hash
        assertEquals(1000, java.nio.ByteBuffer.wrap(f.sent[0]).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4 + 1 + 4 + 4 + 4 + 1))
    }

    @Test fun textRefsWithoutObjectFails() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.textSearch("fx".toByteArray(), 7, 1) } }
        runCurrent()
        f.rpc.onMessage(refs(f.req(0)))
        assertEquals("Respuesta inesperada del agente", r.await().exceptionOrNull()!!.message)
    }

    @Test fun capsGateCommands() = runTest {
        val none = Fake(this, 0)
        assertEquals("La Memoria todavía no está lista en esta app; reintenta en un momento", runCatching { none.rpc.heapHisto() }.exceptionOrNull()!!.message)
        val old = AgentRpc({ }, this, io = EmptyCoroutineContext).also { it.onMessage(AgentMessage.Hello(2, 1, "p", false)) }
        assertEquals("Relanza la app para usar Memoria", runCatching { old.heapHisto() }.exceptionOrNull()!!.message)
        val early = AgentRpc({ }, this, io = EmptyCoroutineContext)
        assertTrue(runCatching { early.heapHisto() }.exceptionOrNull()!!.message!!.contains("reintenta"))
        val noText = Fake(this, 1)
        assertEquals("Esta app no permite buscar texto en la memoria", runCatching { noText.rpc.textSearch(byteArrayOf(1), 1, 0) }.exceptionOrNull()!!.message)
        assertTrue(noText.sent.isEmpty())
    }

    @Test fun nativeFindRangeNeedsCap() = runTest {
        val old = Fake(this, 1)  // agente anterior: HEAP sin NATIVE_FIND_RANGE
        val e = runCatching { old.rpc.nativeFind(byteArrayOf(1), null, 5, from = 0x1000) }.exceptionOrNull()!!
        assertTrue(e.message!!.contains("reinicia la app con el Inspector actual"))
        assertTrue(old.sent.isEmpty())  // no se mandó ni un byte
        val r = async { runCatching { old.rpc.nativeFind(byteArrayOf(1), null, 5) } }  // sin límites: la trama de siempre
        runCurrent()
        assertEquals(1, old.sent.size)
        assertEquals(4 + 1 + 4 + 2 + 4 + 2 + 1, old.sent[0].size)
        old.rpc.onMessage(AgentMessage.NativeHits(old.req(0), false, 1, emptyList()))
        r.await()
        val new = Fake(this, 1 or AgentMessage.AgentCaps.NATIVE_FIND_RANGE)
        val r2 = async { runCatching { new.rpc.nativeFind(byteArrayOf(1), null, 5, to = 0x2000) } }
        runCurrent()
        assertEquals(4 + 1 + 4 + 2 + 4 + 2 + 1 + 24, new.sent[0].size)
        new.rpc.onMessage(AgentMessage.NativeHits(new.req(0), false, 1, emptyList()))
        r2.await()
    }

    @Test fun dexScanNeedsCap() = runTest {
        val old = Fake(this, 1)
        val e = runCatching { old.rpc.dexScan(5, false, 0, 0) }.exceptionOrNull()!!
        assertTrue(e.message!!.contains("reinicia la app con el Inspector actual"))
        assertTrue(old.sent.isEmpty())
        val new = Fake(this, 1 or AgentMessage.AgentCaps.DEX_SCAN)
        val r = async { new.rpc.dexScan(5, true, 0, 0) }
        runCurrent()
        assertEquals(0xA5, new.type(0))
        new.rpc.onMessage(AgentMessage.DexHits(new.req(0), false, 1, 2, listOf(DexHit(0x1000, 100, 35, 1, ""))))
        assertEquals(1, r.await().hits.size)
    }

    @Test fun allocStopsOnFlow() = runTest {
        val f = Fake(this)
        val stop = MutableSharedFlow<Unit>()
        val r = async { f.rpc.alloc(10, 5000, stop) }
        runCurrent()
        val id = f.req(0)
        f.rpc.onMessage(status(id, 0))
        runCurrent()
        stop.emit(Unit)
        runCurrent()
        assertEquals(0x8B, f.type(1))
        f.rpc.onMessage(AgentMessage.AllocStats(id, 0, 1, 10, 5, 50, 1, 0, emptyList(), emptyList()))
        assertEquals(5, r.await().totalCount)
    }

    @Test fun textDanglingObjectBeforeStatus5IsTruncated() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.textSearch("fx".toByteArray(), 7, 1) }
        runCurrent()
        val id = f.req(0)
        listOf(obj(id, 1), refs(id), obj(id, 2), status(id, 5, 9)).forEach { f.rpc.onMessage(it) }
        val v = r.await()
        assertTrue(v.truncated)
        assertEquals(listOf(1L), v.hits.map { it.obj.handle })
    }

    @Test fun textDanglingObjectWithStatus0Fails() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.textSearch("fx".toByteArray(), 7, 1) } }
        runCurrent()
        f.rpc.onMessage(obj(f.req(0), 1)); f.rpc.onMessage(status(f.req(0), 0))
        assertEquals("Respuesta inesperada del agente", r.await().exceptionOrNull()!!.message)
    }

    @Test fun anySendFailureIsDisconnected() = runTest {
        val rpc = AgentRpc({ throw IllegalStateException("no conectado") }, this, io = EmptyCoroutineContext)
        rpc.onMessage(AgentMessage.AgentCaps(1))
        assertEquals("La app se desconectó", runCatching { rpc.heapHisto() }.exceptionOrNull()!!.message)
    }

    @Test fun referrersStaleHandleIsError() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.referrers(1) } }
        runCurrent()
        f.rpc.onMessage(AgentMessage.HeapRefs(f.req(0), 3, emptyList()))  // tolerado: el agente manda REPLY_STATUS 3
        val e = r.await().exceptionOrNull() as MemoryException
        assertEquals(3, e.status)
        val r2 = async { runCatching { f.rpc.referrers(1) } }
        runCurrent()
        f.rpc.onMessage(status(f.req(1), 3, msg = "no existe"))  // lo que manda el agente: sin HEAP_REFS
        assertEquals(3, (r2.await().exceptionOrNull() as MemoryException).status)
    }

    @Test fun referrersFromOldAgentWithoutClosingStatusKeepsRefsOnTimeout() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.referrers(1) }
        runCurrent()
        f.rpc.onMessage(AgentMessage.HeapRefs(f.req(0), 0, listOf(com.lordmacu.inspector.wire.HeapRef(0, 9, "La;", 1, "[0]"))))
        advanceTimeBy(AgentRpc.SHORT_MS + 1)
        val v = r.await()
        assertEquals(1, v.value.refs.size)
        assertEquals(0L, v.pauseNs)
        val none = async { runCatching { f.rpc.referrers(2) } }  // sin nada: el plazo sigue siendo error
        advanceTimeBy(AgentRpc.SHORT_MS + 1)
        assertEquals(4, (none.await().exceptionOrNull() as MemoryException).status)
    }

    @Test fun referrersEndsOnReplyStatusWithPause() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.referrers(1) }
        runCurrent()
        f.rpc.onMessage(AgentMessage.HeapRefs(f.req(0), 0, listOf(com.lordmacu.inspector.wire.HeapRef(0, 9, "La;", 1, "[0]"))))
        runCurrent()
        assertFalse(r.isCompleted)  // el HEAP_REFS solo no cierra: falta el REPLY_STATUS con la pausa
        f.rpc.onMessage(AgentMessage.ReplyStatus(f.req(0), 0, 1, 788_000_000, "ok"))
        val v = r.await()
        assertEquals(788_000_000L, v.pauseNs)
        assertEquals(1, v.value.refs.size)
        assertFalse(v.truncated)
        val cls = async { runCatching { f.rpc.referrers(1L shl 62) } }
        runCurrent()
        f.rpc.onMessage(status(f.req(1), 6, msg = "retenido por de una clase: no disponible"))
        assertEquals(6, (cls.await().exceptionOrNull() as MemoryException).status)
        val lost = async { f.rpc.referrers(2) }  // el HEAP_REFS no entro en la cola: solo REPLY_STATUS 5
        runCurrent()
        f.rpc.onMessage(status(f.req(2), 5))
        assertTrue(lost.await().truncated)
        assertTrue(lost.await().value.refs.isEmpty())
    }

    @Test fun referrersTruncatedAndOpenTruncatedAreFlags() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.referrers(1) }
        runCurrent()
        f.rpc.onMessage(AgentMessage.HeapRefs(f.req(0), 5, emptyList()))
        f.rpc.onMessage(status(f.req(0), 5))
        assertTrue(r.await().truncated)
        val o = async { f.rpc.open(1) }
        runCurrent()
        f.rpc.onMessage(obj(f.req(1), 1)); f.rpc.onMessage(status(f.req(1), 5))
        assertTrue(o.await().truncated)
        val none = async { runCatching { f.rpc.open(1) } }
        runCurrent()
        f.rpc.onMessage(status(f.req(2), 5))
        assertEquals("Resultado recortado", none.await().exceptionOrNull()!!.message)
    }

    @Test fun cancellationCleansPending() = runTest {
        val f = Fake(this)
        val r = launch { runCatching { f.rpc.heapHisto() } }
        runCurrent()
        r.cancel(); runCurrent()
        assertFalse(f.rpc.onMessage(status(f.req(0), 0)))
    }

    @Test fun cancelledAllocSendsStop() = runTest {
        val f = Fake(this)
        val r = launch { runCatching { f.rpc.alloc(10, 5000) } }
        runCurrent()
        f.rpc.onMessage(status(f.req(0), 0)); runCurrent()
        r.cancel(); runCurrent()
        assertEquals(0x8B, f.type(f.sent.size - 1))
    }

    @Test fun busyAllocStartDoesNotStopOtherRun() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.alloc(10, 5000) } }
        runCurrent()
        f.rpc.onMessage(status(f.req(0), 1)); runCurrent()
        assertEquals(1, (r.await().exceptionOrNull() as MemoryException).status)
        assertEquals(1, f.sent.size)  // sin ALLOC_STOP: la corrida ocupada no es nuestra
    }

    @Test fun textRefsStatusHandled() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.textSearch("fx".toByteArray(), 7, 1) }
        runCurrent()
        val id = f.req(0)
        listOf(obj(id, 1), AgentMessage.HeapRefs(id, 5, emptyList()), status(id, 5, 1)).forEach { f.rpc.onMessage(it) }
        assertTrue(r.await().truncated)
        val r2 = async { runCatching { f.rpc.textSearch("fx".toByteArray(), 7, 1) } }
        runCurrent()
        f.rpc.onMessage(obj(f.req(1), 1)); f.rpc.onMessage(AgentMessage.HeapRefs(f.req(1), 3, emptyList()))
        assertEquals(3, (r2.await().exceptionOrNull() as MemoryException).status)
    }

    @Test fun allocWithEmptyStopFlowDoesNotFail() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.alloc(10, 5000) }
        runCurrent()
        f.rpc.onMessage(status(f.req(0), 0)); runCurrent()
        f.rpc.onMessage(AgentMessage.AllocStats(f.req(0), 0, 1, 10, 5, 50, 1, 0, emptyList(), emptyList()))
        assertEquals(5, r.await().totalCount)
        assertEquals(1, f.sent.size)  // sin ALLOC_STOP: terminó solo
    }

    @Test fun concurrentCallersDistinctReqIds() = runTest {
        val f = Fake(this)
        val results = ArrayList<kotlinx.coroutines.Deferred<Long>>()
        for (c in 0 until 10) for (j in 0 until 10) results += async { f.rpc.open(1000L + c * 10 + j).value.handle }
        runCurrent()
        assertEquals(100, f.sent.size)
        val ids = f.sent.indices.map { f.req(it) }
        assertEquals(100, ids.toSet().size)
        // llegan eventos de traza mezclados con las respuestas (en orden inverso): cada una va a su llamador
        for (i in f.sent.indices.reversed()) {
            f.rpc.onMessage(AgentMessage.Enter(1, 1, 0, 7, emptyList()))
            val h = ByteBuffer.wrap(f.sent[i], 9, 8).order(ByteOrder.LITTLE_ENDIAN).long
            f.rpc.onMessage(AgentMessage.HeapObject(f.req(i), h, "La;", 1, 16, null, 0, emptyList()))
            f.rpc.onMessage(status(f.req(i), 0))
        }
        runCurrent()
        assertEquals((0 until 100).map { 1000L + it }, results.map { it.await() })
    }

    @Test fun callWaitsRequestTimeoutPlusFiveSeconds() = runTest {
        val f = Fake(this)
        val r = async { runCatching { f.rpc.call("La;", "m", "()V", true, 0, false, 1000, emptyList()) } }
        runCurrent()
        advanceTimeBy(5_900)
        assertFalse(r.isCompleted)
        advanceTimeBy(200)
        assertEquals("El agente no respondió a tiempo", (r.await().exceptionOrNull() as MemoryException).message)
    }

    @Test fun callReturnsResultWithStatus() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.call("La;", "m", "()I", true, 0, false, 0, emptyList()) }
        runCurrent()
        assertEquals(0x97, f.type(0))
        f.rpc.onMessage(AgentMessage.CallResult(f.req(0), 11, 5, 0, com.lordmacu.inspector.wire.WireValue.Void, "Ljava/lang/X;", "boom"))
        val c = r.await()
        assertEquals(11, c.status)
        assertEquals("boom", c.excMessage)
    }

    @Test fun methodsReturnsList() = runTest {
        val f = Fake(this)
        val r = async { f.rpc.methods("La;", true) }
        runCurrent()
        assertEquals(0x98, f.type(0))
        f.rpc.onMessage(AgentMessage.Methods(f.req(0), 0, listOf(com.lordmacu.inspector.wire.MethodInfo("La;", "s", "(II)I", 9))))
        assertEquals("s", r.await().methods.single().name)
    }

    @Test fun stateWatchReturnsIdAndPending() = runTest {
        val f = Fake(this, 256 or 512)
        val r = async { f.rpc.stateWatch("La;", "x", "", true) }
        runCurrent()
        assertEquals(0x9F, f.type(0))
        f.rpc.onMessage(AgentMessage.ReplyStatus(f.req(0), 0, 0x7000, 0, "pendiente: la clase aún no se cargó"))
        val v = r.await()
        assertEquals(0x7000, v.watchId)
        assertTrue(v.pending)
    }

    @Test fun stateWatchWithoutFieldCapSaysDeviceCannot() = runTest {
        val f = Fake(this, 512)
        val e = try { f.rpc.stateWatch("La;", "x", "", true); null } catch (e: MemoryException) { e }!!
        assertEquals(AgentRpc.NO_FIELD_CAP, e.message)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun stateWatchOldAgentSaysRelaunch() = runTest {
        val f = Fake(this, 1)
        val e = try { f.rpc.stateWatch("La;", "x", "", true); null } catch (e: MemoryException) { e }!!
        assertTrue(e.message!!.startsWith("Relanza la app"))
    }

    @Test fun traceCommandsSendFrames() = runTest {
        val f = Fake(this)
        f.rpc.traceStart(); f.rpc.traceStop(); f.rpc.traceFilters(listOf("io.a."), listOf("io.b."))
        assertEquals(0x81, f.type(0))  // start
        assertEquals(0x82, f.type(1))  // stop
        assertEquals(0x83, f.type(2))  // filters
        assertTrue(f.sent[2].contentEquals(com.lordmacu.inspector.wire.Commands.filters(listOf("io.a."), listOf("io.b."))))
        f.rpc.onDisconnected()
    }
}
