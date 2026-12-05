package com.lordmacu.inspector.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.HookAddResult
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class SessionRecorderTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val stores = HashMap<String, SessionStore>()
    private fun storeFor(pkg: String) = synchronized(stores) { stores.getOrPut(pkg) { SessionStore(ctx, pkg) } }
    private val rec = SessionRecorder(::storeFor) { System.currentTimeMillis() }

    private fun events(n: Int, base: Long = 1): List<AgentMessage> = (0 until n).flatMap {
        listOf(
            AgentMessage.Enter(base + it, 1, 0, 1, listOf(WireValue.IntV(it))),
            AgentMessage.Exit(base + it, 1, 0, 1, false, WireValue.Void),
        )
    }

    @Test fun recordsFullSession() = runBlocking {
        val msgs = listOf(AgentMessage.Hello(1, 5, "com.x", true), AgentMessage.MethodDef(1, "La;", "m", "()V")) +
            events(1000) + AgentMessage.Dropped(7)
        var last: LiveSession? = null
        rec.record("com.x", "1.0", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        val s = storeFor("com.x").sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(7L, s.dropped)
        assertEquals(2000, storeFor("com.x").events(s.id, 0, 5000).size)
        assertEquals(2000, last!!.eventCount)
    }

    @Test fun controlMessagesReachCallbackAndAreNotStored() = runBlocking {
        val got = java.util.Collections.synchronizedList(ArrayList<AgentMessage>())
        val msgs = listOf(
            AgentMessage.Hello(3, 5, "com.ctl", true), AgentMessage.HooksResult(1, 0, listOf(HookAddResult(0x4000, 0))),
            AgentMessage.AgentCaps(3),
        ) + events(2)
        rec.record("com.ctl", "1.0", 5, flow { msgs.forEach { emit(it) } }, { got.add(it) }) {}
        assertEquals(msgs.take(3), got.toList()) // AgentCaps es control: llega al callback y no se graba
        val s = storeFor("com.ctl").sessions().single()
        assertEquals(4, storeFor("com.ctl").events(s.id, 0, 10).size)
        assertEquals(0L, s.hookCount)
    }

    @Test fun closesSessionOnException() = runBlocking {
        val f = flow<AgentMessage> { events(5).forEach { emit(it) }; throw IOException("boom") }
        try { rec.record("com.err", "1.0", 5, f) {} } catch (_: IOException) {}
        val s = storeFor("com.err").sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(10, storeFor("com.err").events(s.id, 0, 100).size)
    }

    @Test fun cancellationClosesSession() = runBlocking {
        val received = kotlinx.coroutines.CompletableDeferred<Unit>()
        val f = flow<AgentMessage> { events(3).forEach { emit(it) }; kotlinx.coroutines.awaitCancellation() }
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            rec.record("com.c", "1", 3, f) { if (it.eventCount >= 6) received.complete(Unit) }
        }
        // Por condición, no por reloj: el grabador ya recibió (y publicó) los 6 eventos.
        kotlinx.coroutines.withTimeout(10_000) { received.await() }
        job.cancelAndJoin()
        val s = storeFor("com.c").sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(6, storeFor("com.c").events(s.id, 0, 100).size)
    }

    @Test fun boundedBufferBackpressuresAndClosesPromptly() = runBlocking {
        val slow = object : SessionStore(ctx, "com.slow") {
            override fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
                Thread.sleep(5)
                super.appendBatch(sessionId, batch)
            }
        }
        val r = SessionRecorder({ slow }, capacity = 1_000, maxBatch = 200) { System.currentTimeMillis() }
        val persisted = java.util.concurrent.atomic.AtomicLong(0)
        var emitted = 0L
        var maxGap = 0L
        var sourceEnd = 0L
        val f = flow {
            events(5_000).forEach {
                emit(it)
                emitted++
                maxGap = maxOf(maxGap, emitted - persisted.get())
            }
            sourceEnd = System.nanoTime()
        }
        r.record("com.slow", "1", 1, f) { persisted.set(it.eventCount) }
        val closeMs = (System.nanoTime() - sourceEnd) / 1_000_000
        // Sin cota el productor iría ~10 000 por delante; acotado: canal + un lote + el elemento en vuelo.
        assertTrue("gap=$maxGap", maxGap <= 1_000 + 200 + 2)
        if (com.lordmacu.inspector.PerfGate.on) assertTrue("cierre en $closeMs ms", closeMs < 2_000)
        val s = slow.sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(10_000L, s.eventCount)
    }

    @Test fun unknownMessagesAreSkippedAndCounted() = runBlocking {
        val msgs = listOf(AgentMessage.Hello(1, 5, "com.u", true), AgentMessage.Unknown(0x40, byteArrayOf(1, 2))) +
            events(2) + AgentMessage.Unknown(0x41, ByteArray(0))
        var last: LiveSession? = null
        rec.record("com.u", "1", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        assertEquals(2L, last!!.unknown)
        assertEquals(4L, last!!.eventCount)
        val s = storeFor("com.u").sessions().single()
        assertEquals(4, storeFor("com.u").events(s.id, 0, 100).size)
    }

    @Test fun nativeLibsPersisted() = runBlocking {
        val libs = listOf(com.lordmacu.inspector.wire.NativeLib(3, "libcronet_fx.so", "/data/app/x/libcronet_fx.so"))
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.nl", true), AgentMessage.NativeLibs(libs), AgentMessage.NativeLibs(libs)) + events(1)
        var last: LiveSession? = null
        rec.record("com.nl", "1", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        assertEquals(libs, last!!.nativeLibs)
        assertEquals(0L, last!!.unknown)
        assertEquals(libs, com.lordmacu.inspector.wire.NativeLibsJson.decode(storeFor("com.nl").sessions().single().nativeLibs))
    }

    @Test fun repeatedNativeLibsWrittenOnce() = runBlocking {
        var calls = 0
        val st = object : SessionStore(ctx, "com.nl1") {
            override fun setNativeLibs(sessionId: Long, json: String) { calls++; super.setNativeLibs(sessionId, json) }
        }
        val l = AgentMessage.NativeLibs(listOf(com.lordmacu.inspector.wire.NativeLib(3, "a", "b")))
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.nl1", true), l, l, l)
        SessionRecorder({ st }, capacity = 100, maxBatch = 10) { System.currentTimeMillis() }
            .record("com.nl1", "1", 5, flow { msgs.forEach { emit(it) } }) { }
        assertEquals(1, calls)
    }

    @Test fun protocolV2IsAccepted() = runBlocking {
        val msgs = listOf(AgentMessage.Hello(2, 5, "com.v2", true)) + events(2)
        var last: LiveSession? = null
        rec.record("com.v2", "1", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        assertEquals(4L, last!!.eventCount)
    }

    @Test fun helloV3Accepted() = runBlocking {
        val reply = AgentMessage.HooksResult(1, 2, emptyList())  // las respuestas no se graban ni cuentan como desconocidas
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.v3", true), reply) + events(2)
        val states = ArrayList<SessionState>()
        var last: LiveSession? = null
        rec.record("com.v3", "1", 5, flow { msgs.forEach { emit(it) } }) { last = it; states += it.state }
        assertTrue(states.toString(), SessionState.RECORDING in states)
        assertEquals(4L, last!!.eventCount)
        assertEquals(0L, last!!.unknown)
    }

    @Test fun newerProtocolVersionFailsAndClosesSession() = runBlocking {
        val f = flow<AgentMessage> { emit(AgentMessage.Hello(4, 5, "com.v", true)); events(3).forEach { emit(it) } }
        val e = org.junit.Assert.assertThrows(UnsupportedProtocolException::class.java) {
            runBlocking { rec.record("com.v", "1", 5, f) {} }
        }
        assertTrue(com.lordmacu.inspector.wire.ProtocolException::class.java.isInstance(e))
        assertEquals("protocolo v4 no soportado", e.message)
        assertNotNull(storeFor("com.v").sessions().single().endedAt)
    }

    @Test fun batchesAreCutByBytes() = runBlocking {
        val batches = java.util.concurrent.atomic.AtomicInteger(0)
        val counting = object : SessionStore(ctx, "com.bytes") {
            override fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
                batches.incrementAndGet()
                super.appendBatch(sessionId, batch)
            }
        }
        // ~8 KiB por mensaje y lotes de 64 KiB: ~8 mensajes por lote aunque el tope por cantidad sea 2000.
        val big = WireValue.Str("x".repeat(4096), false)
        val r = SessionRecorder({ counting }, maxBatchBytes = 64 * 1024, budgetBytes = 256 * 1024) { System.currentTimeMillis() }
        r.record("com.bytes", "1", 1, flow { repeat(200) { emit(AgentMessage.Enter(it.toLong(), 1, 0, 1, listOf(big))) } }) {}
        assertTrue("lotes=${batches.get()}", batches.get() >= 20)
        assertEquals(200L, counting.sessions().single().eventCount)
    }

    @Test fun concurrentRecordsStayIsolated() = runBlocking {
        fun f(n: Int): Flow<AgentMessage> = flow { events(n).forEach { emit(it) } }
        listOf(
            async(kotlinx.coroutines.Dispatchers.Default) { rec.record("com.a", "1", 1, f(30)) {} },
            async(kotlinx.coroutines.Dispatchers.Default) { rec.record("com.b", "1", 2, f(10)) {} },
        ).awaitAll()
        val a = storeFor("com.a"); val b = storeFor("com.b")
        assertEquals(60, a.events(a.sessions().single().id, 0, 1000).size)
        assertEquals(20, b.events(b.sessions().single().id, 0, 1000).size)
    }

    @Test fun recordsHooksAndKeepsBatchesUnderBudget() = runBlocking {
        val sizes = ArrayList<Long>()
        val counting = object : SessionStore(ctx, "com.hooks") {
            override fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
                sizes += batch.sumOf { com.lordmacu.inspector.wire.MessageSize.of(it) }
                super.appendBatch(sessionId, batch)
            }
        }
        val big = WireValue.Bytes(ByteArray(64 * 1024), true, 1 shl 20)
        val msgs = listOf<AgentMessage>(AgentMessage.HookDef(1, "net", "tls.read")) +
            List(200) { AgentMessage.Hook(it.toLong(), 1, 1, 1, 5, listOf(big)) }
        val r = SessionRecorder({ counting }) { System.currentTimeMillis() }
        r.record("com.hooks", "1.0", 5, flow { msgs.forEach { emit(it) } }) {}
        val s = counting.sessions().single()
        assertEquals(200L, s.hookCount)
        assertEquals(0L, s.eventCount)
        var after = 0L; var total = 0
        while (true) { val pg = counting.hooks(s.id, after, 1000, "net"); if (pg.isEmpty()) break; total += pg.size; after = pg.last().seq }
        assertEquals(200, total)
        assertEquals(1, counting.hookDefs(s.id).size)
        assertTrue(sizes.size > 1)
        assertTrue(sizes.all { it <= (4L shl 20) + 128 * 1024 })
    }

    @Test fun hookBackpressureSuspendsProducerWithSmallBudget() = runBlocking {
        // Determinista: appendBatch queda bloqueado en un latch; el productor debe suspenderse por presupuesto
        // (256 KiB / ~64 KiB por mensaje) sin que nada avance, y reanudar al soltar el latch.
        val gate = java.util.concurrent.CountDownLatch(1)
        val inAppend = java.util.concurrent.CountDownLatch(1)
        val store = object : SessionStore(ctx, "com.hookbp") {
            override fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
                inAppend.countDown()
                gate.await()
                super.appendBatch(sessionId, batch)
            }
        }
        val big = WireValue.Bytes(ByteArray(64 * 1024), true, 1 shl 20)
        val r = SessionRecorder({ store }, budgetBytes = 256 * 1024, maxBatch = 1) { System.currentTimeMillis() }
        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        val f = flow {
            repeat(60) {
                emit(AgentMessage.Hook(it.toLong(), 1, 1, 1, 5, listOf(big)))
                emitted.incrementAndGet()
            }
        }
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { r.record("com.hookbp", "1", 1, f) {} }
        assertTrue(inAppend.await(10, java.util.concurrent.TimeUnit.SECONDS))
        // Espera a que el emitido se estabilice (dos lecturas iguales separadas): el productor está suspendido.
        var prev = -1
        var stable = 0
        val deadline = System.nanoTime() + 10_000_000_000L
        while (stable < 5 && System.nanoTime() < deadline) {
            val now = emitted.get()
            if (now == prev) stable++ else { stable = 0; prev = now }
            kotlinx.coroutines.delay(20)
        }
        assertTrue("emitidos=$prev", prev in 1..8)
        gate.countDown()
        job.join()
        assertEquals(60, emitted.get())
        assertEquals(60L, store.sessions().single().hookCount)
    }

    private fun objBatch() = (0 until 200_000).map {
        AgentMessage.Enter(it.toLong(), 1, 0, 1, listOf(WireValue.Obj("La;", it), WireValue.Obj("Lb;", it + 1)))
    }

    /**
     * Review Focus 2: grabar con el indexador de fondo activo no encarece la grabación. Se mide la latencia de cada
     * `appendBatch` (total y el peor lote, que es donde se notaría esperar el candado de escritura), mediana de 5 runs
     * alternados con y sin indexador. Robolectric = SQLite de JVM sobre disco temporal: las cifras son indicativas, no
     * representan Android; los umbrales son holgados a propósito para no ser flaky.
     */
    @Test fun objIndexOverheadVsNoIndexMedians() {
        com.lordmacu.inspector.PerfGate.require()
        val batch = objBatch()
        class R(val total: Long, val worst: Long)
        fun run(pkg: String, index: Boolean): R {
            val st = SessionStore(ctx, pkg).also { it.indexObjects = index }
            val id = st.openSession("1", 1, 1)
            var worst = 0L
            val t0 = System.nanoTime()
            batch.chunked(5_000).forEach {
                val b0 = System.nanoTime(); st.appendBatch(id, it); worst = maxOf(worst, System.nanoTime() - b0)
            }
            val total = System.nanoTime() - t0
            // El indexador de esta sesión termina antes de la siguiente medición (no contamina la siguiente).
            if (index) runBlocking { st.ensureIndexed(id, Long.MAX_VALUE) }
            st.close()
            return R(total, worst)
        }
        run("com.ovh.warm", true)  // calentamiento de JIT/SQLite
        val off = ArrayList<R>(); val on = ArrayList<R>()
        for (i in 0 until 5) { off += run("com.ovh.off$i", false); on += run("com.ovh.on$i", true) }
        fun med(l: List<Long>) = l.sorted()[l.size / 2]
        val bt = med(off.map { it.total }); val it2 = med(on.map { it.total })
        val bw = med(off.map { it.worst }); val iw = med(on.map { it.worst })
        println("OVERHEAD total sin=${bt / 1_000_000} ms con=${it2 / 1_000_000} ms; peor lote sin=${bw / 1_000_000} ms con=${iw / 1_000_000} ms")
        assertTrue("total sin=${bt / 1_000_000} ms, con=${it2 / 1_000_000} ms", it2 < bt * 1.5)
        assertTrue("peor lote sin=${bw / 1_000_000} ms, con=${iw / 1_000_000} ms", iw < bw * 2 + 250_000_000L)
    }

    /** Guarda de rendimiento del indexador: mantiene un ritmo mínimo (eventos/s) al indexar de golpe. */
    @Test fun indexerThroughputGuard() {
        com.lordmacu.inspector.PerfGate.require()
        val st = SessionStore(ctx, "com.ovh.tp").also { it.indexObjects = false }
        val id = st.openSession("1", 1, 1)
        objBatch().chunked(5_000).forEach { st.appendBatch(id, it) }
        val t0 = System.nanoTime()
        assertTrue(com.lordmacu.inspector.store.ObjectIndex.backfill(st, id, 5_000, isCancelled = { false }) {})
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("INDEXER 200000 eventos en $ms ms")
        assertTrue("indexar 200 000 eventos tardó $ms ms", ms < 60_000)
        st.close()
    }

    private fun capMsgs() = listOf(
        AgentMessage.HookDef(1, "capture", "cap.Sesion.iniciar"),
        com.lordmacu.inspector.store.CaptureStoreTest.hook(1, com.lordmacu.inspector.store.CaptureStoreTest.copy("tk-1"), omitted = 3),
    )

    @Test fun captureHooksGoToCapturesNotHooks() = runBlocking {
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.cap1", true)) + capMsgs() + events(1)
        var last: LiveSession? = null
        rec.record("com.cap1", "1.0", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        val st = storeFor("com.cap1"); val s = st.sessions().single()
        assertEquals(0L, s.hookCount)
        assertEquals(0, st.hooks(s.id, 0, 100).size)
        val rows = com.lordmacu.inspector.capture.CaptureRepo(st, s.id, com.lordmacu.inspector.ui.NameResolver.Raw).list()
        assertEquals(1, rows.size); assertEquals("cap.Sesion.iniciar", rows[0].name); assertEquals(3, rows[0].omitted)
        assertEquals(0L, last!!.hooks)
        assertEquals(1L, last!!.captures.getValue("cap.Sesion.iniciar").stored)
    }

    /** R6: los eventos de ganchos `capp.` (capturas de predicado) se cuentan aparte y el freno solo ve el resto. */
    @Test fun predicateCaptureEventsAreCountedApartAndInvisibleToTheBrake() = runBlocking {
        val cs = com.lordmacu.inspector.store.CaptureStoreTest
        val pred = listOf(AgentMessage.HookDef(2, "capture", "capp.K.m")) + (1..50).map { cs.hook(it.toLong(), cs.copy("tk-$it"), id = 2, omitted = 1000) }
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.cap4", true)) + capMsgs() + pred + events(3)  // 3 pares enter/exit = 6 normales
        var last: LiveSession? = null
        rec.record("com.cap4", "1.0", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        val l = last!!
        assertEquals(50L, l.predicateEvents)
        assertEquals(6L, l.brakeCount())
        val brake = AutoBrake(limitPerSec = 10, sustainMs = 0)
        brake.sample(0, 0)
        assertEquals(null, brake.sample(1000, l.brakeCount()))  // 6 ev/s <= 10: con los 50 de predicado serían 56
        assertEquals(50L, l.captures.getValue("capp.K.m").stored)
    }

    @Test fun summaryHookUpdatesCountersOnly() = runBlocking {
        val summary = AgentMessage.Hook(9, 1, 1, 0, 0, listOf(WireValue.IntV(448), WireValue.IntV(7)))
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.cap2", true)) + capMsgs() + summary
        var last: LiveSession? = null
        rec.record("com.cap2", "1.0", 5, flow { msgs.forEach { emit(it) } }) { last = it }
        val st = storeFor("com.cap2"); val s = st.sessions().single()
        assertEquals(1, com.lordmacu.inspector.capture.CaptureRepo(st, s.id, com.lordmacu.inspector.ui.NameResolver.Raw).list().size)
        val live = last!!.captures.getValue("cap.Sesion.iniciar")
        assertEquals(448L, live.omitted); assertEquals(7L, live.trimmed); assertEquals(1L, live.stored)
    }

    @Test fun captureAndEventsSameTransaction() {
        val st = storeFor("com.cap3"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, events(2) + capMsgs())
        assertEquals(4, st.events(id, 0, 100).size)
        assertEquals(1, com.lordmacu.inspector.capture.CaptureRepo(st, id, com.lordmacu.inspector.ui.NameResolver.Raw).list().size)
        // sesión borrada: el lote entero falla tipado y no deja nada
        st.delete(id)
        try { st.appendBatch(id, events(2) + capMsgs()); org.junit.Assert.fail() } catch (_: com.lordmacu.inspector.store.SessionDeletedException) {}
        assertEquals(0, st.events(id, 0, 100).size)
    }

    @Test fun burstOfOneMiBIsSplitInShortTransactions() = runBlocking {
        val calls = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Long>>())  // (bytes de capturas, ms)
        val st = object : SessionStore(ctx, "com.cap.burst") {
            override fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
                val bytes = batch.filterIsInstance<AgentMessage.Hook>().sumOf { h -> h.values.filterIsInstance<WireValue.Bytes>().sumOf { it.data.size.toLong() } }
                val t0 = System.nanoTime()
                super.appendBatch(sessionId, batch)
                calls.add(bytes to (System.nanoTime() - t0) / 1_000_000)
            }
        }
        val r = SessionRecorder({ st }) { System.currentTimeMillis() }
        val big = "x".repeat(2000)
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.cap.burst", true), AgentMessage.HookDef(1, "capture", "cap.Sesion.iniciar")) +
            (1..500).map { com.lordmacu.inspector.store.CaptureStoreTest.hook(it.toLong(), com.lordmacu.inspector.store.CaptureStoreTest.copy("tk-$it-$big")) } + events(3)
        r.record("com.cap.burst", "1.0", 5, flow { msgs.forEach { emit(it) } }) {}
        val id = st.sessions().single().id
        val repo = com.lordmacu.inspector.capture.CaptureRepo(st, id, com.lordmacu.inspector.ui.NameResolver.Raw)
        var n = 0; var after = 0L
        while (true) { val page = repo.list(afterId = after, limit = 200); if (page.isEmpty()) break; n += page.size; after = page.last().id }
        assertEquals(500, n)
        val capCalls = calls.filter { it.first > 0 }
        println("CAPTURE burst ~1 MiB: ${capCalls.size} transacciones de capturas, max ${capCalls.maxOf { it.first } / 1024} KiB, max ${capCalls.maxOf { it.second }} ms por trozo")
        assertTrue("varias transacciones: ${capCalls.size}", capCalls.size >= 5)
        assertTrue("trozo > ~100 KiB: ${capCalls.maxOf { it.first }}", capCalls.all { it.first <= 100 * 1024 })
        if (com.lordmacu.inspector.PerfGate.on) assertTrue("trozo de ${capCalls.maxOf { it.second }} ms", capCalls.all { it.second < 150 })
    }

    @Test fun failedCaptureBatchDoesNotDuplicateOnFinalFlush() = runBlocking {
        val st = object : SessionStore(ctx, "com.cap.fail") {
            override fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
                if (batch.any { it is AgentMessage.Hook }) throw IOException("disco lleno")
                super.appendBatch(sessionId, batch)
            }
        }
        val r = SessionRecorder({ st }) { System.currentTimeMillis() }
        val msgs = listOf(AgentMessage.Hello(3, 5, "com.cap.fail", true)) + capMsgs() + events(2)
        try { r.record("com.cap.fail", "1.0", 5, flow { msgs.forEach { emit(it) } }) {} } catch (_: IOException) {}
        val s = st.sessions().single()
        assertNotNull(s.endedAt)
        assertEquals(4, st.events(s.id, 0, 100).size) // sin el try/finally el flush final reinserta lo ya guardado
    }
}
