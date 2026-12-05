package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.service.StateLive
import com.lordmacu.inspector.state.StateConfig
import com.lordmacu.inspector.state.StateWatch
import com.lordmacu.inspector.store.SessionInfo
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueryHandlersStateTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val store = SessionStore(ctx, "com.state.h").also { it.indexObjects = false }
    private val sid = store.openSession("1", 1, 1)
    private var cfg = StateConfig()
    private var live: LiveSession? = null
    private var now: StateLive? = StateLive(0x7000, "instalada")
    private var unwatched = ArrayList<String>()
    private var limit = 32
    private var fwNow: String? = "Contenedores: activados"
    private val fwCalls = ArrayList<Boolean>()
    @Volatile private var slowSave = false

    private val host = object : QueryHandlers.StateHost {
        override fun config(pkg: String) = cfg
        override fun save(pkg: String, c: StateConfig): Int { if (slowSave) Thread.sleep(2); cfg = c; return 0 }
        override fun live(pkg: String) = live
        override fun mapping(pkg: String, sessionId: Long): Deobfuscator? = null
        override suspend fun watchNow(pkg: String, w: StateWatch) = now
        override suspend fun unwatchNow(pkg: String, key: String): Boolean { unwatched += key; return true }
        override suspend fun frameworksNow(pkg: String, on: Boolean): String? { fwCalls += on; return fwNow }
    }

    private val handlers = object : QueryHandlers(ctx, snapshotter = { null }) {
        override fun stateHost() = host
        override fun stateSession(pkg: String, session: Long?) = store to store.sessions().first { it.id == sid }
    }

    private fun run(line: String) = JSONObject(handlers.state(QueryProtocol.parse(line) as QueryRequest.StateQuery).toString(Charsets.UTF_8))
    private fun liveOn(states: Map<String, StateLive> = emptyMap()) {
        live = LiveSession("com.x", sid, 0, 0, true, SessionState.RECORDING, stateWatches = states)
    }
    private fun hook(seq: Long, v: String) = Hook(seq, 1, 0x7000, 1, 1, listOf(WireValue.Str(v, false), WireValue.Str("token", false), WireValue.Null, WireValue.Str("x.W.m", false), WireValue.IntV(0)))

    @Test fun watchSavesAndAppliesNowWhenRecording() {
        liveOn()
        val j = run("state com.x watch com.x.Sesion.token --initial")
        assertEquals("now", j.getString("applied")); assertEquals(0x7000, j.getInt("watchId"))
        assertEquals("instalada", j.getString("status")); assertEquals(0, j.getInt("outOfLimit"))
        assertEquals(listOf(StateWatch("com.x.Sesion.token", true)), cfg.watches)
    }

    @Test fun returnWatchParsesSigAndSavesAsReturnKind() {
        liveOn()
        val j = run("state com.x watch com.app.Repo.leer%40return --sig %28I%29Ljava%2Flang%2FString%3B")
        assertEquals("now", j.getString("applied"))
        assertEquals("com.app.Repo.leer@return", j.getString("id"))
        assertEquals(listOf(StateWatch("com.app.Repo.leer@return", kind = "return", sig = "(I)Ljava/lang/String;")), cfg.watches)
        run("state com.x watch com.app.Repo.cargar%40return")  // sin firma
        assertEquals(StateWatch("com.app.Repo.cargar@return", kind = "return"), cfg.watches.last())
    }

    /** El agente (o el plan) rechazó la vigilancia: no hay watchId, así que no está aplicada "now". */
    @Test fun watchRejectedByAgentIsNotApplied() {
        liveOn(); now = StateLive(null, "Campo no encontrado")
        val j = run("state com.x watch com.x.Sesion.token")
        assertEquals("error", j.getString("applied")); assertEquals("Campo no encontrado", j.getString("status")); assertTrue(j.isNull("watchId"))
    }

    @Test fun watchWithoutLiveIsSavedForRelaunch() {
        val j = run("state com.x watch com.x.Sesion.token")
        assertEquals("relaunch", j.getString("applied")); assertTrue(j.isNull("watchId"))
        assertEquals("guardada (se aplica al relanzar la app)", j.getString("status"))
        assertEquals(1, cfg.watches.size)
    }

    @Test fun watchOverTheLimitFailsInSpanish() {
        cfg = StateConfig((1..32).map { StateWatch("com.x.C.f$it") })
        try { run("state com.x watch com.x.C.nuevo"); fail("debía fallar") }
        catch (e: QueryException) { assertTrue(e.message, e.message!!.contains("máx. 32 por app")) }
        assertEquals(32, cfg.watches.size)
    }

    @Test fun unwatchRemovesConfigAndCallsLive() {
        liveOn(); cfg = StateConfig(listOf(StateWatch("com.x.Sesion.token")))
        val j = run("state com.x unwatch com.x.Sesion.token")
        assertTrue(j.getBoolean("removed")); assertEquals("now", j.getString("applied"))
        assertTrue(cfg.watches.isEmpty()); assertEquals(listOf("com.x.Sesion.token"), unwatched)
        try { run("state com.x unwatch com.x.Sesion.token"); fail("debía fallar") }
        catch (e: QueryException) { assertEquals("No hay ninguna vigilancia com.x.Sesion.token", e.message) }
    }

    @Test fun listMarksPendingWatchActiveOnceEventsArrive() {
        cfg = StateConfig(listOf(StateWatch("a.b.a", true)))
        assertEquals("guardada", run("state com.x list").getJSONArray("watches").getJSONObject(0).getString("status"))
        liveOn(mapOf("a.b.a" to StateLive(null, "se armará al cargar su clase")))
        store.appendBatch(sid, listOf(HookDef(0x7000, "state", "La/b;.a")))
        fun w() = run("state com.x list").getJSONArray("watches").getJSONObject(0)
        assertEquals("se armará al cargar su clase", w().getString("status"))
        store.appendBatch(sid, listOf(hook(1, "v")))
        val j = run("state com.x list")
        assertEquals("activa", w().getString("status")); assertTrue(w().getBoolean("initial"))
        assertTrue(j.getBoolean("live")); assertEquals(sid, j.getLong("sessionId"))
    }

    /** La rama `Clase.*` de `list`: el comodín queda "activa" si algún campo de la clase tiene eventos. */
    @Test fun listMarksClassWildcardActiveWhenAnyFieldHasEvents() {
        cfg = StateConfig(listOf(StateWatch("a.b.*"), StateWatch("c.d.*")))
        store.appendBatch(sid, listOf(HookDef(0x7000, "state", "La/b;.x"), hook(1, "v")))
        fun st(i: Int) = run("state com.x list").getJSONArray("watches").getJSONObject(i).getString("status")
        liveOn()
        assertEquals("activa", st(0)); assertEquals("guardada", st(1))
    }

    @Test fun frameworksSavesFlagKeepsWatchesAndAppliesNow() {
        liveOn(); cfg = StateConfig(listOf(StateWatch("com.x.Sesion.token")))
        val j = run("state com.x frameworks on")
        assertTrue(j.getBoolean("frameworks")); assertEquals("now", j.getString("applied")); assertEquals("Contenedores: activados", j.getString("status"))
        assertTrue(cfg.frameworks); assertEquals(1, cfg.watches.size); assertEquals(listOf(true), fwCalls)
        assertFalse(run("state com.x frameworks off").getBoolean("frameworks")); assertFalse(cfg.frameworks); assertEquals(listOf(true, false), fwCalls)
    }

    @Test fun frameworksWithoutLiveIsSavedForRelaunch() {
        val j = run("state com.x frameworks on")
        assertEquals("relaunch", j.getString("applied")); assertTrue(cfg.frameworks); assertTrue(fwCalls.isEmpty())
        assertEquals("guardado (se aplica al relanzar la app)", j.getString("status"))
    }

    @Test fun watchAndUnwatchKeepFrameworksFlag() {
        cfg = StateConfig(emptyList(), frameworks = true)
        run("state com.x watch com.x.Sesion.token"); assertTrue(cfg.frameworks)
        run("state com.x unwatch com.x.Sesion.token"); assertTrue(cfg.frameworks)
    }

    @Test fun listReportsFrameworks() {
        assertFalse(run("state com.x list").getBoolean("frameworks"))
        cfg = StateConfig(emptyList(), frameworks = true)
        assertTrue(run("state com.x list").getBoolean("frameworks"))
    }

    @Test fun listReportsFrameworksStatusFromLiveSession() {
        assertTrue(run("state com.x list").isNull("frameworksStatus"))
        live = LiveSession("com.x", sid, 0, 0, true, SessionState.RECORDING, stateFrameworks = "Contenedores: activados")
        assertEquals("Contenedores: activados", run("state com.x list").getString("frameworksStatus"))
    }

    @Test fun historyAndSearchUseSession() {
        store.appendBatch(sid, listOf(HookDef(0x7000, "state", "La/b;.a"), hook(1, "uno"), hook(2, "dos")))
        assertEquals(2, run("state-history com.x live a.b.a").getJSONArray("rows").length())
        assertEquals(1, run("state-history com.x live a.b.a --limit 1").getJSONArray("rows").length())
        assertEquals(1, run("state-search com.x live dos").getJSONArray("matches").length())
        assertEquals("a.b.a", run("state com.x live").getJSONArray("watches").getJSONObject(0).getString("id"))
    }

    @Test fun watchNativeSavesNormalizedKey() {
        liveOn()
        val j = run("state com.x watch-native LibX.so+0x0010 4 --hw")
        assertEquals("now", j.getString("applied"))
        assertEquals("LibX.so+0x10", j.getString("id"))
        assertEquals(listOf(StateWatch("LibX.so+0x10", kind = "hw", len = 4)), cfg.watches)
        try { run("state com.x watch-native 0x7f12 3 --hw"); fail("debía fallar") } catch (e: QueryException) { assertTrue(e.message, e.message!!.contains("1, 2, 4 u 8")) }
    }

    /** I4: la misma ubicación con otro largo o modo quita antes la vieja (libera su ranura hw); solo otro periodo de sondeo, no. */
    @Test fun reAddingNativeWithOtherLenOrModeUnwatchesTheOldFirst() {
        liveOn(); cfg = StateConfig(listOf(StateWatch("libx.so+0x10", kind = "hw", len = 4)))
        run("state com.x watch-native libx.so+0x10 64 --poll 50")
        assertEquals(listOf("libx.so+0x10"), unwatched)
        assertEquals(listOf(StateWatch("libx.so+0x10", kind = "poll", len = 64, periodMs = 50)), cfg.watches)
        run("state com.x watch-native libx.so+0x10 64 --poll 100")
        run("state com.x watch-native libx.so+0x10 64 --poll 100")
        assertEquals(listOf("libx.so+0x10"), unwatched)
    }

    /** El agente no cambia los flags de un campo ya armado: cambiar --full con la sesión viva quita antes la vieja; repetir igual, no. */
    @Test fun reAddingFieldWithOtherFullUnwatchesTheOldFirst() {
        liveOn(); cfg = StateConfig(listOf(StateWatch("com.x.Sesion.token")))
        run("state com.x watch com.x.Sesion.token --full")
        assertEquals(listOf("com.x.Sesion.token"), unwatched)
        assertEquals(listOf(StateWatch("com.x.Sesion.token", full = true)), cfg.watches)
        run("state com.x watch com.x.Sesion.token --full")
        assertEquals(listOf("com.x.Sesion.token"), unwatched)
        run("state com.x watch com.x.Sesion.token")
        assertEquals(listOf("com.x.Sesion.token", "com.x.Sesion.token"), unwatched)
    }

    /** Altas en paralelo (cada conexión en su hilo) quedan todas guardadas: ninguna pisa a otra con una config vieja. */
    @Test fun parallelWatchesAreAllSaved() {
        slowSave = true
        val ts = (0 until 8).map { i -> Thread { run("state com.x watch com.x.Sesion.f$i") } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals((0 until 8).map { "com.x.Sesion.f$it" }.toSet(), cfg.watches.map { it.target }.toSet())
    }

    /** C1: lo que el agente rechazaría (y antes cortaba la conexión en cada arranque) se rechaza aquí, antes de guardar. */
    @Test fun watchRejectsWhatTheAgentWouldBeforeSaving() {
        liveOn()
        for (line in listOf("state com.x watch-native libx.so+0x10 4 --poll 120000",
                "state com.x watch com.app.Sesion.token%3ALjava%2Flang%2FString%3B", "state com.x watch com.app.Sesion.%3Cinit%3E")) {
            try { run(line); fail("debía fallar: $line") } catch (e: QueryException) { assertTrue(e.message, e.message!!.isNotBlank()) }
        }
        assertTrue(cfg.watches.isEmpty())
    }
}
