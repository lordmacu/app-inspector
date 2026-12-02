package com.lordmacu.inspector.analysis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.query.QueryHandlers
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Exit
import com.lordmacu.inspector.wire.AgentMessage.MethodDef
import com.lordmacu.inspector.wire.WireValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProfileStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var n = 0
    private fun store() = SessionStore(ctx, "com.test.prof${n++}").also { it.indexObjects = false }
    private val ms = 1_000_000L
    private fun enter(ts: Long, d: Int, k: Long) = Enter(ts * ms, 7, d, k, emptyList())
    private fun exit(ts: Long, d: Int, k: Long) = Exit(ts * ms, 7, d, k, false, WireValue.Null)

    private fun trace(s: SessionStore, id: Long) = s.appendBatch(
        id,
        listOf(
            MethodDef(1, "Lfx/AlTocar;", "onClick", "()V"), MethodDef(2, "Lfx/Lento;", "calcular", "()V"),
            enter(0, 0, 1), enter(10, 1, 2), exit(75, 1, 2), exit(80, 0, 1),
        ),
    )

    @Test fun saveLoadRoundTrip() {
        val s = store(); val id = s.openSession("1", 7, 1)
        val b = CallTreeBuilder()
        listOf(enter(0, 0, 1), enter(10, 1, 2), exit(75, 1, 2), exit(80, 0, 1)).forEachIndexed { i, m -> b.feed(i + 1L, m) }
        val p = b.finish()
        val j = listOf(Jank(7, 0, 80 * ms, 2L, 0), Jank(7, 90 * ms, 120 * ms, null, 1))
        assertNull(ProfileStore.load(s, id))
        ProfileStore.save(s, id, p, j)
        val (p2, j2) = ProfileStore.load(s, id)!!
        assertEquals(p.methods, p2.methods); assertEquals(p.nodes, p2.nodes); assertEquals(j, j2)
    }

    @Test fun closedSessionCachedLiveNot() {
        val s = store(); val id = s.openSession("1", 7, 1); trace(s, id)
        val h = QueryHandlers(ctx, snapshotter = { null })
        val live = s.sessions().first { it.id == id }
        val p1 = h.analyzeSession(s, live, null).first
        assertEquals(65 * ms, p1.methods[2]!!.selfNs)
        assertNull(ProfileStore.load(s, id))            // viva: no se guarda
        s.closeSession(id, 2, 0)
        val closed = s.sessions().first { it.id == id }
        h.analyzeSession(s, closed, null)
        assertNotNull(ProfileStore.load(s, id))         // cerrada: guardada la primera vez
        val json = JSONObject(String(ProfileJson.profile(ProfileStore.load(s, id)!!.first, s.methods(id), s.threads(id), NameResolver.Raw, 5, null)))
        assertEquals("fx.Lento.calcular", json.getJSONArray("methods").getJSONObject(0).getString("method"))
        assertTrue(json.getJSONArray("threads").getJSONObject(0).getJSONArray("roots").getJSONObject(0).getJSONArray("children").length() == 1)
    }

    @Test fun jankFlagsMainThreadStall() {
        val s = store(); val id = s.openSession("1", 7, 1); trace(s, id)
        val info = s.sessions().first { it.id == id }
        val rep = QueryHandlers(ctx, snapshotter = { null }).analyzeSession(s, info, null).second
        assertEquals(1, rep.janks.size)
        assertEquals(2L, rep.janks[0].responsibleKey)
    }

    private fun appTrace(s: SessionStore, id: Long) = s.appendBatch(
        id,
        listOf(
            MethodDef(1, "Lcom/app/Ui;", "draw", "()V"), MethodDef(2, "Landroid/os/Heavy;", "work", "()V"),
            enter(0, 0, 2), exit(100, 0, 2), enter(110, 0, 1), exit(120, 0, 1),
        ),
    )

    private fun profileJson(s: SessionStore, id: Long, appOnly: Boolean): JSONObject {
        val p = Profiler.let { kotlinx.coroutines.runBlocking { it.forSession(s, id, mainTid = 7) } }
        return JSONObject(String(ProfileJson.profile(p, s.methods(id), s.threads(id), NameResolver.Raw, 10, null, "com.app", appOnly)))
    }

    @Test fun appMethodsRankFirstAndCarryFlag() {
        val s = store(); val id = s.openSession("1", 7, 1); appTrace(s, id)
        val rows = profileJson(s, id, false).getJSONArray("methods")
        assertEquals(2, rows.length())
        assertEquals("com.app.Ui.draw", rows.getJSONObject(0).getString("method"))   // 10 ms, pero es de la app
        assertTrue(rows.getJSONObject(0).getBoolean("app"))
        assertEquals("android.os.Heavy.work", rows.getJSONObject(1).getString("method"))
        assertEquals(false, rows.getJSONObject(1).getBoolean("app"))
    }

    @Test fun appOnlyFiltersFrameworkRows() {
        val s = store(); val id = s.openSession("1", 7, 1); appTrace(s, id)
        val rows = profileJson(s, id, true).getJSONArray("methods")
        assertEquals(1, rows.length())
        assertEquals("com.app.Ui.draw", rows.getJSONObject(0).getString("method"))
    }

    @Test fun concurrentClosedQueriesSaveOnce() {
        val s = store(); val id = s.openSession("1", 7, 1); trace(s, id); s.closeSession(id, 2, 0)
        val closed = s.sessions().first { it.id == id }
        val h = QueryHandlers(ctx, snapshotter = { null })
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val rs = (1..4).map { pool.submit<Pair<Profile, JankReport>> { h.analyzeSession(s, closed, null) } }.map { it.get() }
            rs.forEach { assertEquals(65 * ms, it.first.methods[2]!!.selfNs) }
        } finally { pool.shutdown() }
        val saved = ProfileStore.load(s, id)!!
        assertEquals(65 * ms, saved.first.methods[2]!!.selfNs)
        assertEquals(1, saved.second.size)
        val again = h.analyzeSession(s, closed, null)                        // ya guardado: se carga, sin recalcular
        assertEquals(saved.first.nodes, again.first.nodes)
    }
}
