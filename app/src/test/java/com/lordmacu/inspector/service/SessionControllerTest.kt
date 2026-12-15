package com.lordmacu.inspector.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CapturePlanner
import com.lordmacu.inspector.mapping.AsyncHookPlanner
import com.lordmacu.inspector.mapping.ScreenHookPlanner
import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.state.StateConfig
import com.lordmacu.inspector.state.StateWatch
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.HookAddResult
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionControllerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val stores = HashMap<String, SessionStore>()
    private val recorder = SessionRecorder(
        { p -> synchronized(stores) { stores.getOrPut(p) { SessionStore(ctx, p).also { it.indexObjects = false } } } },
    ) { System.currentTimeMillis() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class FakeLink(val msgs: List<AgentMessage>) : AgentLink {
        override fun send(frame: ByteArray) {}
        override fun messages(): Flow<AgentMessage> = flow { msgs.forEach { emit(it) } }
        override fun close() {}
    }

    private fun controller(gate: CompletableDeferred<Unit>, daemon: Result<Int>, link: AgentLink) = SessionController(
        scope, recorder, { gate.await(); "1.0" to FilterSet(emptyList(), emptyList()) },
        { _, _, _, _, _, _, _, _, _, _, _ -> daemon.map { "ok $it" } }, { link },
    )

    private suspend fun awaitState(c: SessionController, pkg: String, st: SessionState): LiveSession =
        withTimeout(5_000) {
            while (c.live.value[pkg]?.state != st) delay(10)
            c.live.value[pkg]!!
        }

    @Test fun lateFlagReachesDaemonLaunch() = runBlocking {
        var capturedLate: Boolean? = null
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, late, _, _ -> capturedLate = late; Result.success("ok 1") }, { FakeLink(emptyList()) },
        )
        c.launch("com.late", false, late = true)
        withTimeout(5_000) { while (capturedLate == null) delay(10) }
        assertEquals(true, capturedLate)
    }

    @Test fun procsRecordsChildAsAnotherSessionOfTheApp() = runBlocking {
        var launched: Pair<List<String>, Boolean>? = null
        val mainDone = CompletableDeferred<Unit>()
        val mainLink = object : AgentLink {
            override fun send(frame: ByteArray) {}
            override fun messages(): Flow<AgentMessage> = flow { mainDone.await() }  // el principal sigue vivo mientras se graba el hijo
            override fun close() {}
        }
        val childLink = FakeLink(listOf(AgentMessage.Enter(1, 1, 0, 1, listOf(WireValue.IntV(1)))))
        var polls = 0
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, _, procs, wv -> launched = procs to wv; Result.success("ok 7") },
            { pid -> if (pid == 8) childLink else mainLink },
            // el hijo aparece con agente recién en el segundo sondeo (spawnea tarde, p. ej. al dar Play)
            childAgents = { if (++polls < 2) listOf(7 to "com.p") else listOf(7 to "com.p", 8 to "com.p:catalog") },
            childPollMs = 10,
        )
        c.launch("com.p", true, procs = listOf("com.p:catalog"), webviewDbg = true)
        val child = withTimeout(5_000) {
            var s: com.lordmacu.inspector.store.SessionInfo? = null
            while (s == null || s.eventCount < 1) { delay(10); s = synchronized(stores) { stores["com.p"] }?.sessions()?.firstOrNull { it.name.endsWith("· com.p:catalog") } }
            s
        }
        assertEquals(listOf("com.p:catalog") to true, launched)
        assertEquals("Sesión 1.0 · pid 8 · com.p:catalog", child.name)
        assertEquals(SessionState.RECORDING, c.live.value["com.p"]!!.state)   // live sigue siendo el principal
        mainDone.complete(Unit)
        Unit
    }

    @Test fun procsIgnoredByDaemonWarnsAtOnceAndDoesNotWaitForChildren() = runBlocking {
        val mainDone = CompletableDeferred<Unit>()
        val mainLink = object : AgentLink {
            override fun send(frame: ByteArray) {}
            override fun messages(): Flow<AgentMessage> = flow { mainDone.await() }
            override fun close() {}
        }
        var polled = false
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 7 procs-ignored") }, { mainLink },
            childAgents = { polled = true; emptyList() }, childPollMs = 10,
        )
        c.launch("com.r", true, procs = listOf("com.r:x"))
        val s = awaitState(c, "com.r", SessionState.RECORDING)
        assertEquals(7, s.pid)
        assertTrue(s.notice!!.contains("procs no se aplicó"))
        delay(100)
        assertFalse(polled)
        mainDone.complete(Unit)
        Unit
    }

    @Test fun procsChildThatNeverAppearsLeavesANotice() = runBlocking {
        val mainDone = CompletableDeferred<Unit>()
        val mainLink = object : AgentLink {
            override fun send(frame: ByteArray) {}
            override fun messages(): Flow<AgentMessage> = flow { mainDone.await() }
            override fun close() {}
        }
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 7") }, { mainLink },
            childAgents = { listOf(7 to "com.q") }, childWaitMs = 50, childPollMs = 10,
        )
        c.launch("com.q", true, procs = listOf("com.q:x"))
        withTimeout(5_000) { while (c.live.value["com.q"]?.notice?.contains("com.q:x no tuvo agente") != true) delay(10) }
        mainDone.complete(Unit)
        Unit
    }

    @Test fun startingThenFailedOnDaemonError() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val c = controller(gate, Result.failure(RuntimeException("not-enabled")), FakeLink(emptyList()))
        c.launch("com.f", false)
        assertEquals(SessionState.STARTING, c.live.value["com.f"]!!.state)
        gate.complete(Unit)
        assertEquals("daemon: not-enabled", awaitState(c, "com.f", SessionState.FAILED).error)
    }

    @Test fun recordingThenEndedOnStreamEnd() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val msgs = listOf(AgentMessage.Enter(1, 1, 0, 1, listOf(WireValue.IntV(1))))
        val c = controller(gate, Result.success(7), FakeLink(msgs))
        c.launch("com.e", true)
        assertEquals(SessionState.STARTING, c.live.value["com.e"]!!.state)
        gate.complete(Unit)
        val s = awaitState(c, "com.e", SessionState.ENDED)
        assertEquals(1L, s.eventCount)
        assertTrue(s.capturing)
    }

    @Test fun autoBrakeSendsStopOnceAndSetsNotice() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        lateinit var c: SessionController
        val link = object : AgentLink {
            override fun send(frame: ByteArray) { sent.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow {
                repeat(14) { i ->
                    emit(AgentMessage.Enter(i.toLong(), 1, 0, 1, emptyList()))
                    emit(AgentMessage.Exit(i.toLong(), 1, 0, 1, false, WireValue.Void))
                    // Por condición, no por reloj: un lote (y una muestra del freno) por vuelta.
                    withTimeout(10_000) { while ((c.live.value["com.brake"]?.eventCount ?: 0) < 2L * (i + 1)) delay(5) }
                }
            }
            override fun close() {}
        }
        val fake = AtomicLong(0)
        c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 9") }, { link },
            clock = { fake.addAndGet(250) }, newBrake = { AutoBrake(limitPerSec = 1, sustainMs = 2000) },
        )
        c.launch("com.brake", true)
        val s = awaitState(c, "com.brake", SessionState.ENDED)
        assertEquals(1, sent.count { it.contentEquals(Commands.stop()) })
        assertFalse(s.capturing)
        assertTrue(s.notice!!.startsWith("Captura pausada automáticamente ("))
    }

    @Test fun lostLinkWithLiveAppGoesDisconnectedAndReconnects() = runBlocking {
        val connects = Collections.synchronizedList(ArrayList<Int>())
        val launches = AtomicLong(0)
        val failing = object : AgentLink {
            override fun send(frame: ByteArray) {}
            override fun messages(): Flow<AgentMessage> = flow {
                emit(AgentMessage.Enter(1, 1, 0, 1, emptyList()))
                throw java.io.EOFException("trama incompleta")
            }
            override fun close() {}
        }
        val sentAfter = Collections.synchronizedList(ArrayList<ByteArray>())
        val healthy = object : AgentLink {
            override fun send(frame: ByteArray) { sentAfter.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow { emit(AgentMessage.Exit(2, 1, 0, 1, false, WireValue.Void)) }
            override fun close() {}
        }
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(listOf("com.r."), emptyList()) },
            { _, _, _, _, _, _, _, _, _, _, _ -> launches.incrementAndGet(); Result.success("ok 77") },
            { pid -> connects.add(pid); if (connects.size == 1) failing else healthy },
            probe = { _, p -> p == 77 && connects.size == 1 },
        )
        c.launch("com.r", true)
        val d = awaitState(c, "com.r", SessionState.DISCONNECTED)
        assertEquals("io: trama incompleta", d.error)
        assertEquals(77, d.pid)
        assertFalse(d.capturing)
        c.reconnect("com.r")
        val e = awaitState(c, "com.r", SessionState.ENDED)
        assertEquals(1L, launches.get())          // sin relanzar la app
        assertEquals(listOf(77, 77), connects)
        assertEquals(1L, e.eventCount)
        assertTrue(sentAfter.any { it.contentEquals(Commands.filters(listOf("com.r."), emptyList())) })
        assertFalse(sentAfter.any { it.contentEquals(Commands.start()) })  // la captura vuelve apagada
    }

    @Test fun lostLinkWithDeadAppFails() = runBlocking {
        val failing = object : AgentLink {
            override fun send(frame: ByteArray) {}
            override fun messages(): Flow<AgentMessage> = flow { throw java.io.IOException("reset") }
            override fun close() {}
        }
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { failing },
            probe = { _, _ -> false },
        )
        c.launch("com.dead", false)
        assertEquals("io: reset", awaitState(c, "com.dead", SessionState.FAILED).error)
    }

    @Test fun newerProtocolFailsWithoutReconnect() = runBlocking {
        val gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        val c = SessionController(
            scope, recorder, { gate.await(); "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 6") },
            { FakeLink(listOf(AgentMessage.Hello(9, 6, "com.n", false))) }, probe = { _, _ -> true },
        )
        c.launch("com.n", false)
        assertEquals("protocolo v9 no soportado", awaitState(c, "com.n", SessionState.FAILED).error)
    }

    @Test fun orphanAdoptedAfterInspectorRestartCanReconnect() = runBlocking {
        val connects = Collections.synchronizedList(ArrayList<Int>())
        val launches = AtomicLong(0)
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, _, _, _ -> launches.incrementAndGet(); Result.success("ok 1") },
            { pid -> connects.add(pid); FakeLink(listOf(AgentMessage.Enter(1, 1, 0, 1, emptyList()))) },
        )
        c.adoptOrphan("com.o", 4242, "el Inspector se reinició; la app sigue viva")
        val d = c.live.value["com.o"]!!
        assertEquals(SessionState.DISCONNECTED, d.state)
        assertEquals(4242, d.pid)
        c.adoptOrphan("com.o", 9, "x")  // ya conocida: no se pisa
        assertEquals(4242, c.live.value["com.o"]!!.pid)
        c.reconnect("com.o")
        assertEquals(1L, awaitState(c, "com.o", SessionState.ENDED).eventCount)
        assertEquals(listOf(4242), connects)
        assertEquals(0L, launches.get())
    }

    /** Enlace que anota lo enviado y, tras el Hello, espera a que haya salido un HOOKS_ADD (o tras 300 ms si no sale). */
    private class HelloLink(val version: Int, val sent: MutableList<ByteArray>, val result: ((Int) -> AgentMessage)? = null) : AgentLink {
        override fun send(frame: ByteArray) { sent.add(frame) }
        override fun messages(): Flow<AgentMessage> = flow {
            emit(AgentMessage.Hello(version, 5, "com.h", false))
            withTimeoutOrNull(300) { while (sent.none { it.size > 4 && it[4] == 0x85.toByte() }) delay(5) }
            result?.let { emit(it(1)) }
        }
        override fun close() {}
    }

    private fun withMapping(link: AgentLink, pkg: String) = SessionController(
        scope, recorder, { "1.0" to FilterSet(listOf("com.real."), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { link },
        mapping = { _, _ -> deob("com.real.A -> x.y.a:\ncom.real.B -> x.y.b:\nother.C -> z.c:\n") },
    ).also { it.launch(pkg, false) }

    @Test fun helloV3SendsHooksAddAndTranslatedFilters() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = withMapping(HelloLink(3, sent), "com.h3")
        awaitState(c, "com.h3", SessionState.ENDED)
        assertTrue(sent.any { it.contentEquals(Commands.filters(listOf("com.real.", "x."), emptyList())) })
        assertTrue(sent.any { it.contentEquals(Commands.hooksAdd(1, ScreenHookPlanner.plan(deob("com.real.A -> x.y.a:\n")).lines + AsyncHookPlanner.plan(null).lines)) })
    }

    @Test fun helloV2SendsNoHooksAdd() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = withMapping(HelloLink(2, sent), "com.h2")
        awaitState(c, "com.h2", SessionState.ENDED)
        assertTrue(sent.any { it.contentEquals(Commands.filters(listOf("com.real.", "x."), emptyList())) })
        assertFalse(sent.any { it.size > 4 && it[4] == 0x85.toByte() })
    }

    @Test fun hooksResultUpdatesLiveSummary() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        // El HOOKS_ADD lleva las 4 líneas de pantalla seguidas de las async.co.* (al final); el resumen "Pantallas"
        // cuenta SOLO la porción de pantallas: las async (aquí 2 no disponibles + 2 pendientes) no inflan el conteo.
        val res = { req: Int ->
            AgentMessage.HooksResult(
                req, 0, listOf(0, 0, 1, 2, 2, 2, 1, 1).mapIndexed { i, st -> HookAddResult(0x4000 + i, st) },
            ) as AgentMessage
        }
        val c = withMapping(HelloLink(3, sent, res), "com.hr")
        val s = awaitState(c, "com.hr", SessionState.ENDED)
        assertEquals("Pantallas: 2 instalados, 1 se armará al cargar su clase, 1 no disponible", s.screenHooks)
    }

    @Test fun hooksAddOverLimitSetsNoticeInsteadOfSilence() = runBlocking {
        val big = "A".repeat(70_000)
        val map = listOf("androidx.fragment.app.Fragment -> $big:", "    java.lang.String mTag -> a", "    int mFragmentId -> b", "    void onResume() -> c", "    void onPause() -> d").joinToString("\n", postfix = "\n")
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") },
            { HelloLink(3, Collections.synchronizedList(ArrayList())) }, mapping = { _, _ -> deob(map) },
        ).also { it.launch("com.big", false) }
        val s = awaitState(c, "com.big", SessionState.ENDED)
        assertTrue(s.screenHooks, s.screenHooks!!.startsWith("No se pudieron mandar los ganchos de pantalla"))
    }

    @Test fun launchCfgTravelsWithDaemonLaunchAndNotOnReconnect() = runBlocking {
        val cfgs = Collections.synchronizedList(ArrayList<String?>())
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(listOf("com.real."), emptyList()) },
            { _, _, _, _, cfg, _, _, _, _, _, _ -> cfgs.add(cfg); Result.success("ok 5") }, { FakeLink(emptyList()) }, probe = { _, _ -> true },
            mapping = { _, _ -> deob("com.real.A -> x.y.a:\ncom.real.B -> x.y.b:\n") },
        )
        c.launch("com.cf", false)
        awaitState(c, "com.cf", SessionState.DISCONNECTED)
        assertEquals(1, cfgs.size)
        val lines = ScreenHookPlanner.plan(deob("com.real.A -> x.y.a:\n")).lines + AsyncHookPlanner.plan(null).lines
        assertEquals(lines.joinToString("") { "hook $it\n" } + "inc com.real.\ninc x.\n", cfgs[0])
        c.reconnect("com.cf")
        awaitState(c, "com.cf", SessionState.DISCONNECTED)
        assertEquals(1, cfgs.size)  // la reconexión no relanza ni manda otro cfg
    }

    @Test fun oversizeLaunchCfgIsDroppedWithSpanishNotice() = runBlocking {
        val cfgs = Collections.synchronizedList(ArrayList<String?>())
        val huge = (1..20_000).map { "com.p$it." }
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(huge, emptyList()) },
            { _, _, _, _, cfg, _, _, _, _, _, _ -> cfgs.add(cfg); Result.success("ok 5") }, { FakeLink(emptyList()) }, probe = { _, _ -> true },
        )
        c.launch("com.big", false)
        val s = awaitState(c, "com.big", SessionState.DISCONNECTED)
        assertEquals(listOf<String?>(null), cfgs)
        assertTrue(s.notice!!, s.notice!!.contains("El archivo de arranque pasa de 256 KiB"))
    }

    @Test fun tooNewStoreFailsStartWithSpanishMessage() = runBlocking {
        val pkg = "com.too.new"
        SessionStore(ctx, pkg).also { it.openSession("1", 1, 1); it.writableDatabase.version = 99; it.close() }
        val rec = SessionRecorder({ p -> SessionStore(ctx, p) }) { System.currentTimeMillis() }
        val gate = CompletableDeferred<Unit>()
        val c = SessionController(
            scope, rec, { gate.await(); "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 7") }, { FakeLink(emptyList()) },
        )
        c.launch(pkg, false)
        gate.complete(Unit)
        val err = awaitState(c, pkg, SessionState.FAILED).error!!
        assertTrue(err, err.contains("esta base la creó una versión más nueva del Inspector"))
    }

    /** Enlace con memoria: Hello v3 + AGENT_CAPS y, si [waitReq], espera a que salga un comando de memoria antes de cerrar. */
    private class MemLink(val caps: Int, val sent: MutableList<ByteArray>, val waitReq: Boolean) : AgentLink {
        override fun send(frame: ByteArray) { sent.add(frame) }
        override fun messages(): Flow<AgentMessage> = flow {
            emit(AgentMessage.Hello(3, 5, "com.m", false))
            emit(AgentMessage.AgentCaps(caps))
            if (waitReq) withTimeoutOrNull(3_000) { while (sent.none { it.size > 4 && it[4] == 0x86.toByte() }) delay(5) }
        }
        override fun close() {}
    }

    private fun memController(link: AgentLink) = SessionController(
        scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { link },
    )

    private suspend fun awaitRpcGone(c: SessionController, pkg: String) = withTimeout(5_000) { while (c.rpc(pkg) != null) delay(5) }

    @Test fun agentCapsReachesLiveSessionAndRpc() = runBlocking {
        val c = memController(MemLink(129, Collections.synchronizedList(ArrayList()), false))
        c.launch("com.caps", false)
        val s = awaitState(c, "com.caps", SessionState.ENDED)
        assertEquals(129, s.memCaps)
        awaitRpcGone(c, "com.caps")  // el grabador publica ENDED antes de que el finally del controlador retire el rpc
    }

    @Test fun disconnectFailsPendingMemoryRequest() = runBlocking {
        val c = memController(MemLink(1, Collections.synchronizedList(ArrayList()), true))
        c.launch("com.pend", false)
        val rpc = withTimeout(5_000) { while (c.rpc("com.pend")?.caps != 1) delay(5); c.rpc("com.pend")!! }
        val e = runCatching { rpc.heapHisto() }.exceptionOrNull() as com.lordmacu.inspector.memory.MemoryException
        assertEquals("La app se desconectó", e.message)
        awaitState(c, "com.pend", SessionState.ENDED)
        awaitRpcGone(c, "com.pend")
    }

    private fun capController(link: AgentLink, pkg: String) = SessionController(
        scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { link },
        captureConfigs = { listOf(CaptureConfig("com.x.Sesion", "iniciar")) },
    ).also { it.launch(pkg, false) }

    private fun hooksAddLines(sent: List<ByteArray>) = sent.filter { it.size > 4 && it[4] == 0x85.toByte() }

    /** Hello v3 + AGENT_CAPS(caps); espera a que salga un HOOKS_ADD (o 300 ms) y entonces responde con [result]. */
    private class CapLink(val caps: Int, val sent: MutableList<ByteArray>, val result: ((Int) -> AgentMessage)? = null) : AgentLink {
        override fun send(frame: ByteArray) { sent.add(frame) }
        override fun messages(): Flow<AgentMessage> = flow {
            emit(AgentMessage.Hello(3, 5, "com.c", false))
            emit(AgentMessage.AgentCaps(caps))
            withTimeoutOrNull(300) { while (sent.count { it.size > 4 && it[4] == 0x85.toByte() } < 2) delay(5) }
            result?.let { emit(it(2)) }  // reqId 1 = pantallas, 2 = capturas
        }
        override fun close() {}
    }

    @Test fun capturesSentOnHelloWithCap64() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = capController(CapLink(64, sent), "com.cap64")
        awaitState(c, "com.cap64", SessionState.ENDED)
        val line = CapturePlanner.lines(CaptureConfig("com.x.Sesion", "iniciar"), null)
        assertTrue(hooksAddLines(sent).any { it.contentEquals(Commands.hooksAdd(2, line)) })
    }

    @Test fun noCap64NoCaptureLines() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = capController(CapLink(1, sent), "com.nocap")
        val s = awaitState(c, "com.nocap", SessionState.ENDED)
        assertTrue(hooksAddLines(sent).none { it.toString(Charsets.ISO_8859_1).contains("|capture|") })
        assertEquals("Relanza la app para capturar objetos", s.captures.getValue(CaptureConfig("com.x.Sesion", "iniciar").hookName()).note)
    }

    @Test fun hooksResultMarksCaptureUnavailable() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = capController(CapLink(64, sent) { req -> AgentMessage.HooksResult(req, 0, listOf(HookAddResult(0xFFFF, 2))) }, "com.unav")
        val s = awaitState(c, "com.unav", SessionState.ENDED)
        assertEquals(2, s.captures.getValue(CaptureConfig("com.x.Sesion", "iniciar").hookName()).state)
    }

    @Test fun capturesSentOnceAndAfterScreensEvenIfCapsRepeat() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val link = object : AgentLink {
            override fun send(frame: ByteArray) { sent.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow {
                emit(AgentMessage.Hello(3, 5, "com.c", false)); emit(AgentMessage.AgentCaps(64)); emit(AgentMessage.AgentCaps(64))
                withTimeoutOrNull(300) { while (sent.count { it.size > 4 && it[4] == 0x85.toByte() } < 2) delay(5) }
                delay(100)
            }
            override fun close() {}
        }
        val c = capController(link, "com.once")
        awaitState(c, "com.once", SessionState.ENDED)
        val adds = hooksAddLines(sent)
        assertEquals(2, adds.size)  // pantallas, capturas (una sola vez)
        assertTrue(adds[0].toString(Charsets.ISO_8859_1).contains("|screen|"))
        assertTrue(adds[1].toString(Charsets.ISO_8859_1).contains("|capture|"))
    }

    @Test fun addCaptureSendsNewHookToConnectedAgentAndTracksResult() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val configs = java.util.concurrent.CopyOnWriteArrayList<CaptureConfig>()
        fun isCapAdd(f: ByteArray) = f.size > 4 && f[4] == 0x85.toByte() && String(f, Charsets.ISO_8859_1).contains("|capture|")
        val link = object : AgentLink {
            override fun send(frame: ByteArray) { sent.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow {
                emit(AgentMessage.Hello(3, 5, "com.c", false)); emit(AgentMessage.AgentCaps(64))
                withTimeoutOrNull(5_000) { while (sent.count(::isCapAdd) < 1) delay(5) }
                withTimeoutOrNull(5_000) { while (sent.count(::isCapAdd) < 2) delay(5) }
                val req = java.nio.ByteBuffer.wrap(sent.filter(::isCapAdd)[1], 5, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                emit(AgentMessage.HooksResult(req, 0, listOf(HookAddResult(1, 0))))
                delay(200)
            }
            override fun close() {}
        }
        val c = SessionController(scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { link }, captureConfigs = { configs })
        assertEquals(false, c.addCapture("com.addcap", CaptureConfig("com.x.Otra", "m")))  // sin conexión
        configs.add(CaptureConfig("com.x.Sesion", "iniciar"))
        c.launch("com.addcap", false)
        withTimeout(5_000) { while (sent.count(::isCapAdd) < 1) delay(5) }
        val nuevo = CaptureConfig("com.x.Otra", "m"); configs.add(nuevo)
        assertEquals(true, c.addCapture("com.addcap", nuevo))
        val s = awaitState(c, "com.addcap", SessionState.ENDED)
        assertEquals(0, s.captures.getValue(CaptureConfig("com.x.Otra", "m").hookName()).state)
        assertTrue(sent.filter(::isCapAdd)[1].toString(Charsets.ISO_8859_1).contains(CaptureConfig("com.x.Otra", "m").hookName()))
    }

    @Test fun hooksAddFailureShownAsNote() = runBlocking {
        val link = object : AgentLink {
            override fun send(frame: ByteArray) { if (frame.size > 4 && frame[4] == 0x85.toByte() && String(frame, Charsets.ISO_8859_1).contains("|capture|")) throw java.io.IOException("roto") }
            override fun messages(): Flow<AgentMessage> = flow { emit(AgentMessage.Hello(3, 5, "com.c", false)); emit(AgentMessage.AgentCaps(64)); delay(300) }
            override fun close() {}
        }
        val c = capController(link, "com.fail")
        val s = awaitState(c, "com.fail", SessionState.ENDED)
        assertTrue(s.captures.getValue(CaptureConfig("com.x.Sesion", "iniciar").hookName()).note!!.contains("roto"))
    }

    @Test fun liveCaptureWithoutReplyTimesOutAndLateResultStillApplies() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val configs = java.util.concurrent.CopyOnWriteArrayList<CaptureConfig>()
        fun isCapAdd(f: ByteArray) = f.size > 4 && f[4] == 0x85.toByte() && String(f, Charsets.ISO_8859_1).contains("|capture|")
        lateinit var c: SessionController
        var sawNoReply = false
        val link = object : AgentLink {
            override fun send(frame: ByteArray) { sent.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow {
                emit(AgentMessage.Hello(3, 5, "com.c", false)); emit(AgentMessage.AgentCaps(64))
                withTimeoutOrNull(5_000) { while (sent.count(::isCapAdd) < 2) delay(5) }
                // Sin respuesta: vence el plazo y se ve "Sin respuesta del agente"; después llega tarde y corrige.
                sawNoReply = withTimeoutOrNull(5_000) { while (c.live.value["com.latecap"]?.captures?.get(CaptureConfig("com.x.Otra", "m").hookName())?.note != "Sin respuesta del agente") delay(5); true } == true
                val req = java.nio.ByteBuffer.wrap(sent.filter(::isCapAdd)[1], 5, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                emit(AgentMessage.HooksResult(req, 0, listOf(HookAddResult(1, 0))))
                delay(200)
            }
            override fun close() {}
        }
        c = SessionController(scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { link }, captureConfigs = { configs })
        c.capReplyTimeoutMs = 100
        configs.add(CaptureConfig("com.x.Sesion", "iniciar"))
        c.launch("com.latecap", false)
        withTimeout(5_000) { while (sent.count(::isCapAdd) < 1) delay(5) }
        val nuevo = CaptureConfig("com.x.Otra", "m"); configs.add(nuevo)
        assertEquals(true, c.addCapture("com.latecap", nuevo))
        val s = awaitState(c, "com.latecap", SessionState.ENDED)
        assertTrue(sawNoReply)
        assertEquals(0, s.captures.getValue(CaptureConfig("com.x.Otra", "m").hookName()).state)
    }

    @Test fun helloVersionSurvivesRecorderPublishAndPicksOldAgentMessage() = runBlocking {
        val link = object : AgentLink {
            override fun send(frame: ByteArray) {}
            override fun messages(): Flow<AgentMessage> = flow { emit(AgentMessage.Hello(2, 5, "com.c", false)); delay(300) }
            override fun close() {}
        }
        val c = capController(link, "com.oldagent")
        val s = awaitState(c, "com.oldagent", SessionState.ENDED)
        assertEquals(2, s.helloVersion)
        assertEquals(com.lordmacu.inspector.ui.bubble.MemUnavailable.OLD_AGENT, com.lordmacu.inspector.ui.bubble.memUnavailableKind(SessionState.RECORDING, s.helloVersion))
        assertEquals(com.lordmacu.inspector.ui.bubble.MemUnavailable.NOT_READY, com.lordmacu.inspector.ui.bubble.memUnavailableKind(SessionState.RECORDING, 0))
        assertEquals(com.lordmacu.inspector.ui.bubble.MemUnavailable.ENDED, com.lordmacu.inspector.ui.bubble.memUnavailableKind(SessionState.FAILED, 2))
        assertEquals(com.lordmacu.inspector.ui.bubble.MemUnavailable.DISCONNECTED, com.lordmacu.inspector.ui.bubble.memUnavailableKind(SessionState.DISCONNECTED, 2))
    }

    /** Hello v3 + AGENT_CAPS; contesta cada STATE_WATCH (0x9F) con un id estable por (clase, campo), como la tabla idempotente del agente. */
    private class ReplyingLink(val caps: Int, val sent: MutableList<ByteArray>, val firstHookState: Int = 1, val earlyZeroCaps: Boolean = false, val pendingAdds: Int = 0, val earlyGapMs: Long = 50) : AgentLink {
        private val ids = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private var adds = 0
        override fun send(frame: ByteArray) { sent.add(frame) }
        override fun messages(): Flow<AgentMessage> = flow {
            emit(AgentMessage.Hello(3, 5, "com.s", false))
            if (earlyZeroCaps) { emit(AgentMessage.AgentCaps(0)); delay(earlyGapMs) }  // cliente temprano: el agente anuncia 0 bits antes de VMInit
            emit(AgentMessage.AgentCaps(caps))
            var seen = 0  // sent es de este enlace: arrancar en sent.size perdía las tramas mandadas antes de colectar
            while (true) {
                val n = sent.size
                while (seen < n) {
                    val f = sent[seen++]
                    if (f.size >= 9 && f[4] == 0xA0.toByte()) { emit(AgentMessage.ReplyStatus(java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(5), 0, 0, 0, "")); continue }
                    if (f.size >= 10 && f[4] == 0xA1.toByte()) { emit(AgentMessage.ReplyStatus(java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(5), 0, f[9].toLong(), 0, "")); continue }
                    if (f.size > 10 && f[4] == 0x85.toByte() && String(f, Charsets.ISO_8859_1).contains("state.flow")) {
                        val bb = java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        val pend = adds++ < pendingAdds  // las primeras: clases aún sin cargar (todo pendiente)
                        emit(AgentMessage.HooksResult(bb.getInt(5), 0, List(bb.getShort(9).toInt()) { HookAddResult(0x4000 + it, if (pend) 1 else if (it == 0) firstHookState else 0) })); continue
                    }
                    if (f.size < 14 || f[4] != 0x9F.toByte()) continue
                    val bb = java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val req = bb.getInt(5)
                    if (f[9] != 0.toByte()) { // nativa: misma id para la misma trama (idempotente)
                        val k = "n" + f.drop(9).joinToString("") { "%02x".format(it) }
                        emit(AgentMessage.ReplyStatus(req, 0, ids.getOrPut(k) { 0x7100 + ids.size }.toLong(), 0, "instalada")); continue
                    }
                    var o = 10
                    val parts = (0..1).map { val len = bb.getInt(o); o += 4; String(f, o, len, Charsets.UTF_8).also { o += len } }
                    val id = ids.getOrPut(parts.joinToString("|")) { 0x7000 + ids.size }
                    emit(AgentMessage.ReplyStatus(req, 0, id.toLong(), 0, "instalada"))
                }
                delay(5)
            }
        }
        override fun close() {}
    }

    private fun stateController(link: AgentLink, watches: List<StateWatch>, cfgs: MutableList<String?> = ArrayList(), probe: Boolean = false, perfOn: () -> Result<Unit> = { Result.success(Unit) }, frameworks: Boolean = false, fwRefreshMs: Long = 2_000, perfOff: () -> Result<Unit> = { Result.success(Unit) }) = SessionController(
        scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, cfg, _, _, _, _, _, _ -> cfgs.add(cfg); Result.success("ok 5") }, { link },
        probe = { _, _ -> probe }, stateConfig = { StateConfig(watches, frameworks) }, perfOn = perfOn, fwRefreshMs = fwRefreshMs, perfOff = perfOff,
    )

    private fun stateFrames(sent: List<ByteArray>) = sent.filter { it.size > 4 && it[4] == 0x9F.toByte() }
    private val twoWatches = listOf(StateWatch("com.x.Sesion.token"), StateWatch("com.x.Sesion.*"))

    private suspend fun awaitWatches(c: SessionController, pkg: String, n: Int): Map<String, StateLive> = withTimeout(5_000) {
        while ((c.live.value[pkg]?.stateWatches?.values?.count { it.note != null } ?: 0) < n) delay(10)
        c.live.value[pkg]!!.stateWatches
    }

    @Test fun stateWatchesSentOnConnectAndKeptInLive() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), twoWatches)
        c.launch("com.st1", false)
        val w = awaitWatches(c, "com.st1", 2)
        assertEquals(2, stateFrames(sent).size)
        assertEquals(mapOf("com.x.Sesion.token" to StateLive(0x7000, "instalada"), "com.x.Sesion.*" to StateLive(0x7001, "instalada")), w)
        c.shutdown(2_000)
    }

    @Test fun stateWatchesResentOnReconnectKeepSameIds() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), twoWatches)
        c.launch("com.st2", false)
        val before = awaitWatches(c, "com.st2", 2)
        c.reconnect("com.st2")
        withTimeout(5_000) { while (stateFrames(sent).size < 4) delay(10) }
        val after = awaitWatches(c, "com.st2", 2)
        assertEquals(4, stateFrames(sent).size)
        assertEquals(2, after.values.map { it.watchId }.distinct().size)
        assertEquals(before, after)
        c.shutdown(2_000)
    }

    @Test fun noFieldCapMarksWatchesWithSpanishNoteAndKeepsMemory() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 512, sent), twoWatches)
        c.launch("com.st3", false)
        val w = awaitWatches(c, "com.st3", 2)
        assertTrue(stateFrames(sent).isEmpty())
        assertTrue(w.values.all { it.note == AgentRpc.NO_FIELD_CAP })
        assertTrue(c.live.value["com.st3"]!!.memCaps and 1 != 0)
        c.shutdown(2_000)
    }

    @Test fun unresolvedPlanIsSkippedWithNoticeInsteadOfSent() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { ReplyingLink(1 or 256 or 512, sent) },
            mapping = { _, _ -> deob("com.x.Sesion -> a.b:\n    java.lang.String otro -> a\n") },
            stateConfig = { StateConfig(listOf(StateWatch("com.x.Sesion.token"))) },
        )
        c.launch("com.st4", false)
        val w = awaitWatches(c, "com.st4", 1)
        assertTrue(stateFrames(sent).isEmpty())
        assertEquals("Campo no encontrado en el mapping", w.getValue("com.x.Sesion.token").note)
        c.shutdown(2_000)
    }

    @Test fun launchCfgCarriesWatchLines() = runBlocking {
        val cfgs = Collections.synchronizedList(ArrayList<String?>())
        val c = stateController(FakeLink(emptyList()), listOf(StateWatch("com.x.Sesion.token")), cfgs, probe = true)
        c.launch("com.st5", false)
        awaitState(c, "com.st5", SessionState.DISCONNECTED)
        assertTrue(cfgs[0]!!, cfgs[0]!!.contains("watch Lcom/x/Sesion;|token||\n"))
    }

    @Test fun launchCfgCarriesPrearmedNativeHookAndBpLinesOnlyWithIntervene() = runBlocking {
        val cfgs = Collections.synchronizedList(ArrayList<String?>())
        fun ctl(iv: Boolean) = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, cfg, _, _, _, _, _, _ -> cfgs.add(cfg); Result.success("ok 5") }, { FakeLink(emptyList()) }, probe = { _, _ -> true },
            allowIntervene = { iv },
            nativeHookConfigs = { listOf(com.lordmacu.inspector.memory.NativeHookConfig("libcrypto.so", "SHA256_Update", "x1:64")) },
            bpConfigs = { listOf(
                com.lordmacu.inspector.intervene.BpConfig("com.x.Auth.login", "(Ljava/lang/String;)Z", once = true, timeoutS = 20, cond = "arg0 == \"a|b\""),
                com.lordmacu.inspector.intervene.BpConfig("com.x.Auth.sinFirma"),  // sin firma ni mapping: no se puede resolver
            ) },
        )
        val s = ctl(true).let { c -> c.launch("com.pre", false); awaitState(c, "com.pre", SessionState.DISCONNECTED) }
        assertTrue(cfgs[0]!!, cfgs[0]!!.contains("nhook libcrypto.so|SHA256_Update|x1:64|0|1\n"))
        // método ya en nombres del dex (sin mapping: los reales), timeout en ms y la condición al final aunque lleve '|'
        assertTrue(cfgs[0]!!, cfgs[0]!!.contains("bp Lcom/x/Auth;|login|(Ljava/lang/String;)Z|-1|1|20000|arg0 == \"a|b\"\n"))
        assertFalse(cfgs[0]!!, cfgs[0]!!.contains("sinFirma"))
        assertTrue(s.notice.orEmpty(), s.notice.orEmpty().contains("Punto de parada com.x.Auth.sinFirma sin pre-armar"))
        cfgs.clear()
        ctl(false).let { c -> c.launch("com.pre2", false); awaitState(c, "com.pre2", SessionState.DISCONNECTED) }
        assertFalse(cfgs[0]?.contains("nhook ") ?: false)  // sin "Permitir intervenir" no se pre-arman
        assertFalse(cfgs[0]?.contains("bp ") ?: false)
    }

    @Test fun prearmedHwNativeHookPinsPerfBeforeLaunchAndFailureAddsNotice() = runBlocking {
        val calls = Collections.synchronizedList(ArrayList<String>())
        fun ctl(iv: Boolean, dump: String, pin: () -> Result<Unit>) = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) },
            { _, _, _, _, _, _, _, _, _, _, _ -> calls += "launch"; Result.success("ok 5") }, { FakeLink(emptyList()) }, probe = { _, _ -> true },
            allowIntervene = { iv }, pinPerf = { calls += "pin"; pin() },
            nativeHookConfigs = { listOf(com.lordmacu.inspector.memory.NativeHookConfig("libc.so", "open", dump, hw = true)) },
        )
        ctl(true, "") { Result.success(Unit) }.let { c -> c.launch("com.hw1", false); awaitState(c, "com.hw1", SessionState.DISCONNECTED) }
        assertEquals(listOf("pin", "launch"), calls.toList())
        calls.clear()
        val s = ctl(true, "") { Result.failure(java.io.IOException("daemon caído")) }.let { c -> c.launch("com.hw2", false); awaitState(c, "com.hw2", SessionState.DISCONNECTED) }
        assertTrue(s.notice.orEmpty(), s.notice.orEmpty().contains("perf_event_paranoid"))
        calls.clear()
        ctl(false, "") { Result.success(Unit) }.let { c -> c.launch("com.hw3", false); awaitState(c, "com.hw3", SessionState.DISCONNECTED) }
        assertEquals(listOf("launch"), calls.toList())  // sin "Permitir intervenir" no hay nhook que fijar
        calls.clear()
        val big = ctl(true, "x".repeat(300_000)) { Result.success(Unit) }.let { c -> c.launch("com.hw4", false); awaitState(c, "com.hw4", SessionState.DISCONNECTED) }
        assertEquals(listOf("launch"), calls.toList())  // cfg demasiado grande: nada pre-armado
        assertTrue(big.notice.orEmpty(), big.notice.orEmpty().contains("no se armaron"))
    }

    @Test fun liveStateWatchNowReturnsStatus() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), emptyList())
        c.launch("com.st6", false)
        withTimeout(5_000) { while (c.rpc("com.st6")?.caps != (1 or 256 or 512)) delay(5) }
        val r = c.stateWatchNow("com.st6", StateWatch("com.x.Sesion.token", initial = true))
        assertEquals(StateLive(0x7000, "instalada"), r)
        assertEquals(1.toByte(), stateFrames(sent).single().last())
        assertEquals(r, c.live.value["com.st6"]!!.stateWatches["com.x.Sesion.token"])
        assertTrue(c.stateUnwatchNow("com.st6", "com.x.Sesion.token"))
        assertEquals(null, c.live.value["com.st6"]!!.stateWatches["com.x.Sesion.token"])
        c.shutdown(2_000)
    }

    @Test fun liveWatchBeforeTheRealCapsWaitsForThemAndIsInstalled() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 256 or 512, sent, earlyZeroCaps = true, earlyGapMs = 400), emptyList())
        c.launch("com.st9", false)
        // dentro de la ventana del cliente temprano (caps 0 durante 400 ms): sin esperar a las reales, el rpc la rechazaba
        var r: StateLive? = null  // null = el controlador aún no registró sus altas (antes de conectar)
        withTimeout(5_000) { while (r == null) { r = c.stateWatchNow("com.st9", StateWatch("com.x.Sesion.token", initial = true)); if (r == null) delay(5) } }
        assertEquals(StateLive(0x7000, "instalada"), r)
        c.shutdown(2_000)
    }

    @Test fun nativeHwWatchCallsPerfOnThenSends() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val order = Collections.synchronizedList(ArrayList<String>())
        val hw = StateWatch("libx.so+0x10", kind = "hw", len = 4)
        val poll = StateWatch("0x7f12", kind = "poll", len = 64, periodMs = 100)
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), listOf(hw, poll), perfOn = { order += "perf:" + stateFrames(sent).size; Result.success(Unit) })
        c.launch("com.nat1", false)
        val w = awaitWatches(c, "com.nat1", 2)
        assertEquals(listOf("perf:0"), order)  // una vez, antes de mandar ninguna
        assertEquals(2, stateFrames(sent).size)
        assertEquals(setOf("libx.so+0x10", "0x7f12"), w.keys)
        assertTrue(w.values.all { it.note == "instalada" })
        c.shutdown(2_000)
    }

    @Test fun nativeHwPerfFailureNotesAndRetriesOnNextWatch() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        var calls = 0
        val hw = StateWatch("libx.so+0x10", kind = "hw", len = 4)
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), listOf(hw), perfOn = { calls++; Result.failure(java.io.IOException("daemon caído")) })
        c.launch("com.nat2", false)
        val n = awaitWatches(c, "com.nat2", 1).getValue("libx.so+0x10").note!!
        assertTrue(n, n.contains("perf_event_paranoid") && n.contains("daemon caído"))
        c.stateWatchNow("com.nat2", hw)
        assertEquals(2, calls)  // no se marcó perfDone: reintenta
        c.shutdown(2_000)
    }

    @Test fun perfOffOnlyWhenTheLastHwWatchIsRemovedAndPerfOnAgainForTheNext() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val calls = Collections.synchronizedList(ArrayList<String>())
        val hw1 = StateWatch("libx.so+0x10", kind = "hw", len = 4)
        val hw2 = StateWatch("libx.so+0x20", kind = "hw", len = 4)
        val poll = StateWatch("0x7f12", kind = "poll", len = 64, periodMs = 100)
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), listOf(hw1, hw2, poll),
            perfOn = { calls += "on"; Result.success(Unit) }, perfOff = { calls += "off"; Result.success(Unit) })
        c.launch("com.nat3", false)
        awaitWatches(c, "com.nat3", 3)
        assertTrue(c.stateUnwatchNow("com.nat3", hw1.key))
        assertTrue(c.stateUnwatchNow("com.nat3", poll.key))
        assertEquals(listOf("on"), calls)  // queda hw2: paranoid sigue bajo
        assertTrue(c.stateUnwatchNow("com.nat3", hw2.key))
        assertEquals(listOf("on", "off"), calls)
        assertEquals("instalada", c.stateWatchNow("com.nat3", hw1)?.note)
        assertEquals(listOf("on", "off", "on"), calls)
        c.shutdown(2_000)
        withTimeout(2_000) { while (calls.size < 4) delay(5) }
        assertEquals(listOf("on", "off", "on", "off"), calls)  // al cerrar, el hw que quedaba devuelve paranoid
    }

    @Test fun aFailedPerfOffIsRetriedByTheNextReleaseEvenWithNothingLeftToRemove() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val calls = Collections.synchronizedList(ArrayList<String>())
        var failOff = true
        val hw = StateWatch("libx.so+0x10", kind = "hw", len = 4)
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), listOf(hw),
            perfOn = { calls += "on"; Result.success(Unit) },
            perfOff = { if (failOff) { failOff = false; calls += "off-falla"; Result.failure(java.io.IOException("daemon ocupado")) } else { calls += "off"; Result.success(Unit) } })
        c.launch("com.nat4", false)
        awaitWatches(c, "com.nat4", 1)
        assertTrue(c.stateUnwatchNow("com.nat4", hw.key))
        assertEquals(listOf("on", "off-falla"), calls)
        c.shutdown(2_000)  // ya no queda ninguna, pero perf sigue bajo: se reintenta
        assertEquals(listOf("on", "off-falla", "off"), calls)
    }

    /** Contesta la vigilancia --hw y corta la conexión: con la app viva (probe) paranoid sigue bajo; muerta, vuelve. */
    private fun hwThenCut(sent: MutableList<ByteArray>) = object : AgentLink {
        override fun send(frame: ByteArray) { sent.add(frame) }
        override fun messages(): Flow<AgentMessage> = flow {
            emit(AgentMessage.Hello(3, 5, "com.s", false)); emit(AgentMessage.AgentCaps(1 or 256 or 512))
            withTimeoutOrNull(3_000) { while (stateFrames(sent).isEmpty()) delay(5) }
            val f = stateFrames(sent).first()
            emit(AgentMessage.ReplyStatus(java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(5), 0, 0x7100, 0, "instalada"))
            delay(100)
        }
        override fun close() {}
    }

    @Test fun hwWatchKeepsPerfWhileTheAppLivesAndRestoresWhenItDies() = runBlocking {
        for (alive in listOf(true, false)) {
            val sent = Collections.synchronizedList(ArrayList<ByteArray>())
            val calls = Collections.synchronizedList(ArrayList<String>())
            val pkg = "com.hwcut$alive"
            val c = stateController(hwThenCut(sent), listOf(StateWatch("libx.so+0x10", kind = "hw", len = 4)), probe = alive,
                perfOn = { calls += "on"; Result.success(Unit) }, perfOff = { calls += "off"; Result.success(Unit) })
            c.launch(pkg, false)
            awaitRpcGone(c, pkg)
            if (alive) { awaitState(c, pkg, SessionState.DISCONNECTED); delay(200); assertEquals(listOf("on"), calls) }
            else { withTimeout(2_000) { while (calls.size < 2) delay(5) }; assertEquals(listOf("on", "off"), calls) }
            c.shutdown(2_000)
        }
    }

    @Test fun lateSetStateAfterDisconnectDoesNotRepopulateWatches() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val link = object : AgentLink {  // corta sin contestar el STATE_WATCH: su fallo llega tras disconnected()
            override fun send(frame: ByteArray) { sent.add(frame) }
            override fun messages(): Flow<AgentMessage> = flow {
                emit(AgentMessage.Hello(3, 5, "com.s", false)); emit(AgentMessage.AgentCaps(1 or 256 or 512))
                withTimeoutOrNull(3_000) { while (stateFrames(sent).isEmpty()) delay(5) }
            }
            override fun close() {}
        }
        val c = stateController(link, twoWatches.take(1), probe = true)
        c.launch("com.late", false)
        awaitState(c, "com.late", SessionState.DISCONNECTED)
        awaitRpcGone(c, "com.late")
        delay(200)
        assertEquals(emptyMap<String, StateLive>(), c.live.value["com.late"]!!.stateWatches)
    }

    private val FW_CAPS = 1 or 256 or 512 or 1024
    private fun fwFrames(sent: List<ByteArray>) = synchronized(sent) { sent.toList() }.withIndex().filter { it.value.size > 4 && it.value[4] == 0xA1.toByte() }
    private fun presetAdds(sent: List<ByteArray>) = synchronized(sent) { sent.toList() }.withIndex()
        .filter { it.value.size > 4 && it.value[4] == 0x85.toByte() && String(it.value, Charsets.ISO_8859_1).contains("state.flow") }

    @Test fun frameworksOnSendsToggleThenHooksAdd() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(FW_CAPS, sent), emptyList(), frameworks = true)
        c.launch("com.fw1", false)
        withTimeout(5_000) { while (c.live.value["com.fw1"]?.stateFrameworks == null) delay(10) }
        val a1 = fwFrames(sent).single(); val add = presetAdds(sent).single()
        assertEquals(1.toByte(), a1.value.last())
        assertTrue("0xA1 antes de 0x85", a1.index < add.index)
        val t = c.live.value["com.fw1"]!!.stateFrameworks!!
        assertTrue(t, t.startsWith("Contenedores: ") && t.contains("no encontrado (sin mapping o la app no lo usa)"))
        c.shutdown(2_000)
    }

    @Test fun frameworksOnWaitsForTheRealCapsAfterTheEarlyZero() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(FW_CAPS, sent, earlyZeroCaps = true), emptyList(), frameworks = true)
        c.launch("com.fw9", false)
        withTimeout(5_000) { while (c.live.value["com.fw9"]?.stateFrameworks?.contains(Regex("^Contenedores: [0-9]+ instalado")) != true) delay(10) }
        assertEquals(1, fwFrames(sent).size)
        c.shutdown(2_000)
    }

    @Test fun frameworksSummaryIsRefreshedWhileHooksArePending() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(FW_CAPS, sent, firstHookState = 0, pendingAdds = 2), emptyList(), frameworks = true, fwRefreshMs = 20)
        c.launch("com.fw10", false)
        withTimeout(5_000) { while (c.live.value["com.fw10"]?.stateFrameworks?.contains(Regex("^Contenedores: [0-9]+ instalado")) != true) delay(10) }
        assertEquals(3, presetAdds(sent).size)  // 2 con todo pendiente + el que ya ve lo armado; luego no repite
        delay(300)
        assertEquals(3, presetAdds(sent).size)
        c.shutdown(2_000)
    }

    @Test fun frameworksOffByDefaultSendsNothing() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(FW_CAPS, sent), emptyList())
        c.launch("com.fw2", false)
        withTimeout(5_000) { while (c.rpc("com.fw2")?.caps != FW_CAPS) delay(5) }
        delay(200)
        assertTrue(fwFrames(sent).isEmpty() && presetAdds(sent).isEmpty())
        assertEquals(null, c.live.value["com.fw2"]!!.stateFrameworks)
        c.shutdown(2_000)
    }

    @Test fun frameworksOnWithNewAgentButNoFwCapSaysRomCannot() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 256 or 512, sent), emptyList(), frameworks = true)
        c.launch("com.fw3", false)
        withTimeout(5_000) { while (c.live.value["com.fw3"]?.stateFrameworks == null) delay(10) }
        val t = c.live.value["com.fw3"]!!.stateFrameworks!!
        assertTrue(t, t.startsWith("Contenedores: ") && !t.contains("Relanza") && t.contains("Este dispositivo no permite"))  // agente nuevo (bit 512): relanzar no lo arregla
        assertTrue(fwFrames(sent).isEmpty() && presetAdds(sent).isEmpty())
        c.shutdown(2_000)
    }

    @Test fun frameworksOnWithOldAgentSaysRelaunch() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1, sent), emptyList(), frameworks = true)
        c.launch("com.fw8", false)
        withTimeout(5_000) { while (c.live.value["com.fw8"]?.stateFrameworks == null) delay(10) }
        assertEquals("Contenedores: Relanza la app para vigilar contenedores", c.live.value["com.fw8"]!!.stateFrameworks)
        c.shutdown(2_000)
    }

    @Test fun missingStateCmdsBitNotesRelaunch() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(1 or 256, sent), twoWatches)
        c.launch("com.nobit", false)
        val w = awaitWatches(c, "com.nobit", 2)
        assertTrue(w.values.all { it.note == "Relanza la app para vigilar estado (agente anterior)" })
        assertTrue(stateFrames(sent).isEmpty())
        c.shutdown(2_000)
    }

    @Test fun liveOnSummaryCountsSkippedFromCurrentPlanEvenIfOffAtLaunch() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = SessionController(
            scope, recorder, { "1.0" to FilterSet(emptyList(), emptyList()) }, { _, _, _, _, _, _, _, _, _, _, _ -> Result.success("ok 5") }, { ReplyingLink(FW_CAPS, sent) },
            // updateState ausente -> setValue y compareAndSet; compareAndSet solo inlineado: un omitido en el plan
            mapping = { _, _ -> deob("kotlinx.coroutines.flow.StateFlowImpl -> a.b:\n    void setValue(java.lang.Object) -> c\n" +
                "    1:2:boolean compareAndSet(java.lang.Object,java.lang.Object):319 -> x\n    1:2:void otro():5 -> x\n") },
            stateConfig = { StateConfig() },
        )
        c.launch("com.fw7", false)
        withTimeout(5_000) { while (c.rpc("com.fw7")?.caps != FW_CAPS) delay(5) }
        c.stateFrameworksNow("com.fw7", true)
        withTimeout(5_000) { while (c.live.value["com.fw7"]?.stateFrameworks?.contains("omitido") != true) delay(10) }
        c.shutdown(2_000)
    }

    @Test fun launchCfgCarriesPresetHookLinesWhenOn() = runBlocking {
        val on = Collections.synchronizedList(ArrayList<String?>()); val off = Collections.synchronizedList(ArrayList<String?>())
        stateController(FakeLink(emptyList()), emptyList(), on, probe = true, frameworks = true).also { it.launch("com.fw4", false); awaitState(it, "com.fw4", SessionState.DISCONNECTED) }
        stateController(FakeLink(emptyList()), emptyList(), off, probe = true).also { it.launch("com.fw5", false); awaitState(it, "com.fw5", SessionState.DISCONNECTED) }
        assertTrue(on[0]!!, on[0]!!.contains("hook Lkotlinx/coroutines/flow/StateFlowImpl;|updateState|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|\n"))
        assertTrue(off[0] == null || !off[0]!!.contains("state.flow"))
        assertTrue(on[0]!!, on[0]!!.contains("frameworks on\n"))  // I1: la categoría nace encendida en VMInit
        assertTrue(off[0] == null || !off[0]!!.contains("frameworks"))
    }

    @Test fun liveFrameworksNowTogglesWithoutRelaunch() = runBlocking {
        val sent = Collections.synchronizedList(ArrayList<ByteArray>())
        val c = stateController(ReplyingLink(FW_CAPS, sent), emptyList())
        assertEquals(null, c.stateFrameworksNow("com.fw6", true))
        c.launch("com.fw6", false)
        withTimeout(5_000) { while (c.rpc("com.fw6")?.caps != FW_CAPS) delay(5) }
        assertTrue(c.stateFrameworksNow("com.fw6", true)!!.startsWith("Contenedores"))
        withTimeout(5_000) { while (presetAdds(sent).isEmpty()) delay(5) }
        assertEquals(1.toByte(), fwFrames(sent).single().value.last()); assertEquals(1, presetAdds(sent).size)
        assertTrue(c.stateFrameworksNow("com.fw6", false)!!.startsWith("Contenedores"))
        assertEquals(listOf<Byte>(1, 0), fwFrames(sent).map { it.value.last() })
        assertEquals(1, presetAdds(sent).size)
        c.shutdown(2_000)
    }
}
