package com.lordmacu.inspector.analysis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
class SeqTimeTest {
    private val ms = 1_000_000L
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    /** ts de cada seq (1..n): tres hilos que se drenan por turnos, con desorden de hasta 20 ms. */
    private fun skewed(n: Int, rnd: Random) = LongArray(n + 1) { i -> if (i == 0) 0 else i * ms - rnd.nextLong(0, 20) * ms }

    @Test fun pureBoundsCoverTheWindowWith20msSkew() {
        val ts = skewed(2000, Random(7))
        val probe = SeqTime.Probe { s -> if (s in 1..2000) s to ts[s.toInt()] else null }
        val lo = SeqTime.boundBefore(1, 2000, probe, 700 * ms, 100 * ms)
        val hi = SeqTime.boundAfter(1, 2000, probe, 900 * ms, 100 * ms)
        val inWindow = (1..2000).filter { ts[it] in 700 * ms..900 * ms }
        assertTrue("lo=$lo antes de ${inWindow.first()}", lo <= inWindow.first())
        assertTrue("hi=$hi después de ${inWindow.last()}", hi >= inWindow.last())
        assertTrue(hi - lo < 400)  // y la cota es razonablemente ajustada
    }

    @Test fun gapsAndEdges() {
        val rows = listOf(10L to 100L, 20L to 200L, 30L to 300L)
        val probe = SeqTime.Probe { s -> rows.firstOrNull { r -> r.first >= s } }
        assertEquals(20L, SeqTime.boundBefore(10, 30, probe, 150, 0).let { b -> rows.first { r -> r.first >= b }.first })
        assertEquals(30L, SeqTime.boundBefore(10, 30, probe, 10_000, 0))        // nada cumple: el último
        assertEquals(0L, SeqTime.boundBefore(1, 0, probe, 5, 0))                 // sin filas
    }

    private fun storeWith(name: String): Pair<SessionStore, Long> {
        val st = SessionStore(ctx, "com.seq.$name")
        return st to st.openSession("1", 1, 0)
    }

    @Test fun eventBoundsAreSafeWith20msSkew() {
        val (st, id) = storeWith("seqtime.events")
        val rnd = Random(3)
        val ts = skewed(600, rnd)
        st.appendBatch(id, (1..600).map { AgentMessage.Enter(ts[it], 1 + it % 3, 0, 1, emptyList()) })
        val lo = SeqTime.eventSeqAtOrBefore(st, id, 200 * ms)
        val hi = SeqTime.eventSeqAtOrAfter(st, id, 400 * ms)
        val inWindow = (1..600).filter { ts[it] in 200 * ms..400 * ms }
        assertTrue(lo <= inWindow.first()); assertTrue(hi >= inWindow.last())
    }

    @Test fun hookSeqIndependentFromEventSeq() {
        val (st, id) = storeWith("seqtime.hooks")
        st.appendBatch(id, listOf(AgentMessage.HookDef(1, "ui", "ui.click")))
        // 100 eventos hasta 1 s y solo 10 ganchos, en otro rango de ts
        st.appendBatch(id, (1..100).map { AgentMessage.Enter(it * 10 * ms, 1, 0, 1, emptyList()) })
        st.appendBatch(id, (1..10).map { AgentMessage.Hook(5_000 * ms + it * ms, 1, 1, 0, 0, emptyList()) })
        assertEquals(10L, SeqTime.hookSeqAtOrAfter(st, id, 6_000 * ms))
        assertEquals(1L, SeqTime.hookSeqAtOrBefore(st, id, 5_000 * ms, 0))
        assertEquals(100L, SeqTime.eventSeqAtOrAfter(st, id, 6_000 * ms))
        assertEquals(0L, SeqTime.hookSeqAtOrBefore(st, id + 1, 0))   // otra sesión: vacía
    }
}
