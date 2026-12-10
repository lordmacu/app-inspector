package com.lordmacu.inspector.intervene

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.store.InterventionStore
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.IvFrameInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import com.lordmacu.inspector.wire.Commands
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class InterventionRepoTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var n = 0

    private inner class Fx(scope: TestScope, var allowed: Boolean = true, var caps: Int = 0xFF, var reply: Boolean = true, constReq: Boolean = false) {
        val sent = ArrayList<ByteArray>()
        val store = SessionStore(ctx, "com.iv${n++}").also { it.indexObjects = false }
        val sid = store.openSession("1.0", 1, 1)
        private var req = 0
        lateinit var rpc: AgentRpc
        init {
            rpc = AgentRpc(
                { f ->
                    sent += f
                    if (reply) rpc.onMessage(AgentMessage.ReplyStatus(ByteBuffer.wrap(f, 5, 4).order(ByteOrder.LITTLE_ENDIAN).int, 0, 1, 0, ""))
                },
                scope, { if (constReq) 1 else ++req }, EmptyCoroutineContext,
            )
            rpc.onMessage(AgentMessage.AgentCaps(caps))
        }
        fun repo(sessionId: Long = sid) = InterventionRepo(rpc, store, sessionId, { allowed }, { caps }, { 1000L })
    }

    private fun bp() = BreakpointSpec("La;", "m", "()I")
    private fun rule() = ValueRuleSpec("La;", "m", "()I", 0, 0, InputValue.I(99))
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun gateOffRefusesWithoutSending() = runTest {
        val f = Fx(this, allowed = false); val r = f.repo()
        val msg = "La intervención está apagada para esta app: actívala en Apps"
        val ops: List<suspend () -> Unit> = listOf(
            { r.addBreakpoint(bp()) }, { r.removeBreakpoint(1) }, { r.resume(-1) }, { r.frame(1, 0) }, { r.setLocal(1, 0, 0, InputValue.Null) },
            { r.addRule(rule()) }, { r.removeRule(1) }, { r.addNetRule(NetRuleSpec("", "*", 200, emptyList(), ByteArray(0))) }, { r.removeNetRule(1) },
        )
        for (op in ops) assertEquals(msg, runCatching { op() }.exceptionOrNull()?.message)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun noCapRequiresRelaunch() = runTest {
        val f = Fx(this, caps = 1); val r = f.repo()
        assertEquals("Relanza la app para intervenir", runCatching { r.addBreakpoint(bp()) }.exceptionOrNull()?.message)
        assertTrue(f.sent.isEmpty())
        assertTrue(r.state.value.pendingRelaunch)
    }

    @Test fun addRuleSendsGoldenCommand() = runTest {
        val f = Fx(this, constReq = true); val r = f.repo()
        assertEquals(1, r.addBreakpoint(bp()))
        assertEquals(2, r.addRule(rule()))
        assertArrayEquals(hex("26000000 91 01000000 0200 03000000 4c613b 01000000 6d 03000000 282949 00 00 01 63000000 00000000 00"), f.sent[1])
        assertEquals(setOf(2), r.state.value.rules.keys)
        assertEquals(1, InterventionStore.rules(f.store, f.sid).count { it.kind == "rule" })
    }

    @Test fun cancelledAddRuleClearsWhatAgentMayHaveApplied() = runTest {
        val f = Fx(this, reply = false); val r = f.repo()
        val job = launch { r.addRule(rule()) }
        runCurrent()
        assertEquals(1, f.sent.size)
        job.cancel()
        runCurrent()
        assertEquals(2, f.sent.size)
        assertEquals(Commands.ivRuleClear(99, 1)[4], f.sent[1][4])
        assertTrue(r.state.value.rules.isEmpty())
        advanceUntilIdle()
    }

    @Test fun timedOutAddBreakpointClearsIt() = runTest {
        val f = Fx(this, reply = false); val r = f.repo()
        val job = async { runCatching { r.addBreakpoint(bp()) } }
        runCurrent()
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(2, f.sent.size)
        assertEquals(Commands.ivBpClear(99, 1)[4], f.sent[1][4])
        advanceUntilIdle()
        assertTrue(job.await().exceptionOrNull() is InterventionException)
    }

    @Test fun invalidConditionRejectedBeforeSending() = runTest {
        val f = Fx(this); val r = f.repo()
        val e = runCatching { r.addBreakpoint(bp().copy(cond = "arg0 ~ 1")) }.exceptionOrNull()
        assertTrue(e is InterventionException)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun removeMarksRowRemoved() = runTest {
        val f = Fx(this); val r = f.repo()
        val id = r.addNetRule(NetRuleSpec("GET", "https://a/*", 200, listOf("X" to "1"), "hola".toByteArray()))
        assertEquals(setOf(id), r.state.value.netRules.keys)
        r.removeNetRule(id)
        assertTrue(r.state.value.netRules.isEmpty())
        val row = InterventionStore.rules(f.store, f.sid).single()
        assertEquals(1000L, row.removedTs)
        assertTrue(row.spec.contains("aG9sYQ=="))  // cuerpo en base64
    }

    @Test fun holdWithoutAgentSupportSaysSoAndSendsNothing() = runTest {
        val f = Fx(this, caps = 0xFF); val r = f.repo()
        r.onMessage(AgentMessage.IvParked(5, 1, 0, 10, 7, 30_000, 0x99, emptyList(), emptyList()))
        val e = runCatching { r.hold(5) }.exceptionOrNull()
        assertTrue(e!!.message!!.contains("no soporta mantener la pausa"))
        r.holdQuiet(5, this)   // wait/frame: en silencio
        advanceUntilIdle()
        assertTrue(f.sent.isEmpty())
    }

    @Test fun waitAndFrameRenewWithoutBlockingEvenIfAgentIsSilent() = runTest {
        val f = Fx(this, caps = 0xFF or 2048, reply = false); val r = f.repo()
        r.onMessage(AgentMessage.IvParked(5, 1, 0, 10, 7, 30_000, 0x99, emptyList(), emptyList()))
        r.holdQuiet(5, this)   // vuelve de inmediato aunque el agente no conteste
        runCurrent()
        assertEquals(1, f.sent.size)
        assertEquals(4, f.sent.single().last().toInt())
    }

    @Test fun holdSendsMode4AndRenewsState() = runTest {
        val f = Fx(this, caps = 0xFF or 2048); val r = f.repo()
        r.onMessage(AgentMessage.IvParked(5, 1, 0, 10, 7, 30_000, 0x99, emptyList(), emptyList()))
        r.hold(5)
        assertEquals(1, f.sent.size)
        assertEquals(4, f.sent.single().last().toInt())
        assertEquals(1000L, r.state.value.parked.getValue(5).renewedMs)
    }

    @Test fun onceBreakpointDisappearsWhenItFiresAndIsClearedNatively() = runTest {
        val f = Fx(this, constReq = true); val r = f.repo()
        val id = r.addBreakpoint(BreakpointSpec("La;", "m", "()I", once = true))
        val keep = r.addBreakpoint(bp())
        f.sent.clear()
        r.onMessage(AgentMessage.IvParked(5, id, 0, 10, 7, 30_000, 0x99, emptyList(), emptyList()))
        assertEquals(setOf(keep), r.state.value.breakpoints.keys)   // ya no figura, sin esperar al cliente
        r.reapOnce()
        assertEquals(1, f.sent.size)   // un ivBpClear del once
        r.reapOnce()
        assertEquals(1, f.sent.size)   // y solo una vez
    }

    @Test fun clearAllAlsoClearsFiredOnceEntries() = runTest {
        val f = Fx(this, constReq = true); val r = f.repo()
        val once = r.addBreakpoint(BreakpointSpec("La;", "m", "()I", once = true))
        r.addBreakpoint(bp())
        r.onMessage(AgentMessage.IvParked(5, once, 0, 10, 7, 30_000, 0x99, emptyList(), emptyList()))
        f.sent.clear()
        assertEquals(2, r.clearBreakpoints())
        assertEquals(2, f.sent.size)   // BP_CLEAR del once ya disparado + el otro
        assertTrue(r.state.value.breakpoints.isEmpty())
    }

    @Test fun clearAllRemovesEveryBreakpoint() = runTest {
        val f = Fx(this); val r = f.repo()
        r.addBreakpoint(bp()); r.addBreakpoint(bp())
        f.sent.clear()
        assertEquals(2, r.clearBreakpoints())
        assertTrue(r.state.value.breakpoints.isEmpty())
        assertEquals(2, f.sent.size)
    }

    @Test fun parkedThenResumedUpdatesState() = runTest {
        val f = Fx(this); val r = f.repo()
        val fr = listOf(IvFrameInfo("La;", "m", "()I", 0, 3))
        assertTrue(r.onMessage(AgentMessage.IvParked(5, 1, 0, 10, 7, 30_000, 0x99, fr, emptyList())))
        assertEquals(setOf(5), r.state.value.parked.keys)
        assertEquals(7, r.state.value.parked.getValue(5).tid)
        assertTrue(r.onMessage(AgentMessage.IvResumed(5, 0, 1234)))
        assertTrue(r.state.value.parked.isEmpty())
        val p = InterventionStore.parks(f.store, f.sid).single()
        assertEquals(0, p.resumeReason); assertTrue(p.resumedTs != null); assertTrue(p.frames.contains("\"line\":3"))
        assertFalse(r.onMessage(AgentMessage.Dropped(1)))
    }

    @Test fun everyIvEventRecorded() = runTest {
        val f = Fx(this); val r = f.repo()
        for (i in 1..100) r.onMessage(AgentMessage.IvEvent(i.toLong(), 1, i % 9, i, i.toLong(), "e$i"))
        r.flush()
        val rows = InterventionStore.log(f.store, f.sid, 0, 1000)
        assertEquals(100, rows.size)
        assertEquals((1..100).map { "e$it" }, rows.map { it.detail })
        assertEquals((1L..100L).toList(), rows.map { it.seq })
    }

    @Test fun undoAllClearsStateEvenWithoutReply() = runTest {
        val f = Fx(this); val r = f.repo()
        r.addBreakpoint(bp()); r.addRule(rule())
        f.reply = false
        val job = async { r.undoAll() }
        runCurrent(); advanceTimeBy(10_001); job.await()
        val s = r.state.value
        assertTrue(s.breakpoints.isEmpty() && s.rules.isEmpty() && s.netRules.isEmpty() && s.parked.isEmpty())
        assertEquals(0x95, f.sent.last()[4].toInt() and 0xFF)
        r.flush()
        assertTrue(InterventionStore.log(f.store, f.sid, 0, 10).single().detail.contains("no confirmó"))
        assertTrue(InterventionStore.rules(f.store, f.sid).all { it.removedTs != null })
    }

    @Test fun gateTurnedOffTriggersUndoAll() = runTest {
        val f = Fx(this); val r = f.repo()
        r.addRule(rule())
        f.allowed = false
        r.gateChanged()
        assertTrue(r.state.value.rules.isEmpty())
        assertFalse(r.state.value.allowed)
        assertEquals(0x95, f.sent.last()[4].toInt() and 0xFF)
    }

    @Test fun rulesNotRestoredInNewSession() = runTest {
        val f = Fx(this); val r = f.repo()
        r.addRule(rule())
        val s2 = f.store.openSession("1.0", 2, 2)
        val r2 = f.repo(s2)
        assertTrue(r2.state.value.rules.isEmpty())
        assertTrue(InterventionStore.rules(f.store, s2).isEmpty())
        assertEquals(1, r2.addRule(rule()))  // los ids empiezan de nuevo en cada sesión
    }
}
