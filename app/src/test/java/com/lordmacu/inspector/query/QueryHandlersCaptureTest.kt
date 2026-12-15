package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CaptureRepo
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.service.CaptureLive
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.store.CaptureHookCounts
import com.lordmacu.inspector.store.CaptureStoreTest
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.ClassInfo
import com.lordmacu.inspector.wire.ClassMember
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueryHandlersCaptureTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val saved = ArrayList<CaptureConfig>()
    private var live: LiveSession? = null
    private var accept = true
    private val added = ArrayList<CaptureConfig>()
    private val store = SessionStore(ctx, "com.cap.h").also { it.indexObjects = false }
    private val sid = store.openSession("1", 1, 1)

    private val classCalls = ArrayList<Triple<String, Int, Int>>()
    private val classModes = ArrayList<Int>()
    private var stateOnAdd = 0
    private var map: Deobfuscator? = null
    private var byQuery: ((String) -> AgentMessage.ClassList)? = null
    private var classList = AgentMessage.ClassList(0, false, 0, 0, emptyList())
    private var pager: ((Int) -> AgentMessage.ClassList)? = null  // si está, responde por `from`

    private var hookRows = listOf(CaptureHookCounts(1, CaptureConfig("com.x.Sesion", "iniciar").hookName(), 4, 2))

    private val host = object : QueryHandlers.CaptureHost {
        override fun configs(pkg: String) = saved.toList()
        override fun save(pkg: String, list: List<CaptureConfig>): Int { saved.clear(); saved.addAll(list); return 0 }
        override fun live(pkg: String) = live
        override fun mapping(pkg: String, sessionId: Long): Deobfuscator? = map
        override fun hookCounts(pkg: String, sessionId: Long) = hookRows
        override fun addCapture(pkg: String, cfg: CaptureConfig): Boolean {
            added += cfg
            if (accept) live = live!!.copy(captures = live!!.captures + (cfg.hookName() to CaptureLive(stateOnAdd)))
            return accept
        }
    }

    private val handlers = object : QueryHandlers(ctx, snapshotter = { null }) {
        override fun captureHost() = host
        override fun captureRepo(pkg: String, session: Long?) = CaptureRepo(store, sid, NameResolver.Raw) to sid
        override fun classesPage(pkg: String, mode: Int, query: String, from: Int, max: Int): AgentMessage.ClassList { classCalls += Triple(query, from, max); classModes += mode; return byQuery?.invoke(query) ?: pager?.invoke(from) ?: classList }
    }

    private fun run(line: String) = handlers.memory(QueryProtocol.parse(line) as QueryRequest.MemoryQuery).toString(Charsets.UTF_8)
    private fun err(line: String): String = try { run(line); fail("debía fallar"); "" } catch (e: QueryException) { e.message!! }
    private fun liveOn() { live = LiveSession("com.x", 7, 0, 0, true, SessionState.RECORDING) }

    @Test fun captureReplacesWholeConfigAndEchoesOptions() {
        saved += CaptureConfig("com.x.Sesion", "iniciar", depth = 6, perSec = 99, nodes = 512)
        val j = JSONObject(run("capture com.x com.x.Sesion.iniciar --depth 2 --no-ret"))
        val c = saved.single()
        assertEquals(2, c.depth); assertFalse(c.copyRet); assertEquals(20, c.perSec); assertEquals(128, c.nodes)  // reemplazo, no mezcla
        assertEquals(2, j.getInt("depth")); assertFalse(j.getBoolean("ret")); assertEquals(20, j.getInt("rate"))
        assertEquals("relaunch", j.getString("applied"))
        assertTrue(added.isEmpty())  // no era nuevo: no se manda en vivo
        assertTrue(j.getString("state").startsWith("guardada (se aplica al relanzar"))
    }

    @Test fun noStackFlagIsSavedAndStackDefaultsOn() {
        run("capture com.x com.x.Sesion.iniciar --no-stack")
        assertFalse(saved.single().stack)
        assertTrue(saved.single().defaultLine().endsWith(",nostack"))
        run("capture com.x com.x.Sesion.iniciar")
        assertTrue(saved.single().stack)
    }

    @Test fun clearEmptiesSavedConfigsAndReportsCount() {
        saved += CaptureConfig("com.x.A", "m"); saved += CaptureConfig("com.x.B", "n", predicate = true)
        val j = JSONObject(run("capture com.x --clear"))
        assertEquals(2, j.getInt("cleared")); assertEquals("relaunch", j.getString("applied"))
        assertTrue(saved.isEmpty())
        assertEquals(0, JSONObject(run("capture com.x --clear")).getInt("cleared"))
    }

    @Test fun hookNamesSurviveClear() {
        // tras --clear no queda config, pero los ganchos grabados (puntual, de predicado, con sufijo) se siguen filtrando por prefijo
        val n = handlers.captureHookNames("com.x", sid, "com.x.Sesion.iniciar")
        assertTrue("cap.Sesion.iniciar" in n && "capp.Sesion.iniciar" in n)
    }

    @Test fun plannedNamesAreAuthoritativeAcrossSameSimpleName() {
        saved += CaptureConfig("a.Token", "read"); saved += CaptureConfig("b.Token", "read")
        val a = handlers.captureHookNames("com.x", sid, "a.Token.read")
        val b = handlers.captureHookNames("com.x", sid, "b.Token.read")
        assertEquals(1, a.size); assertEquals(1, b.size)
        assertTrue(a != b && a[0] != "cap.Token.read" && b[0] != "cap.Token.read")
    }

    @Test fun identityComesFromInstalledHooksNotTodaysPlan() {
        // a.Token.read se armó sola (gancho instalado: cap.Token.read); luego se añadió b.Token.read y hoy ambos planean nombres con sufijo
        saved += CaptureConfig("a.Token", "read"); saved += CaptureConfig("b.Token", "read")
        val installed = listOf("cap.Token.read", "cap.Token.read_cached", "cap.Other.read")
        val a = handlers.captureHookNames("com.x", sid, "a.Token.read", installed)
        assertTrue("cap.Token.read" in a)           // la captura histórica de a no desaparece
        assertTrue("cap.Token.read_cached" !in a && "cap.Other.read" !in a)  // ni otro método ni otro sufijo
        // el nombre planeado de b pertenece a b: no se le atribuye a a
        val b = handlers.captureHookNames("com.x", sid, "b.Token.read", installed + handlers.captureHookNames("com.x", sid, "b.Token.read"))
        val aPlanned = handlers.captureHookNames("com.x", sid, "a.Token.read").single()
        assertTrue(aPlanned !in b)
        // INVARIANTE: el gancho pelado legacy no se puede atribuir a ninguna de las dos clases: sale como NO verificado para ambas
        assertEquals(setOf("cap.Token.read"), handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", installed).unverified)
        assertEquals(setOf("cap.Token.read"), handlers.resolveCaptureHooks("com.x", sid, "b.Token.read", installed).unverified)
        // lo planeado hoy para esa clase y presente en la sesión SÍ está verificado
        val plannedA = handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(aPlanned))
        assertTrue(plannedA.unverified.isEmpty() && aPlanned in plannedA.names)
    }

    @Test fun bareHookNameIsNeverVerifiedEvenIfTodaysPlanReusesIt() {
        // a.Token.read grabó cap.Token.read; se limpia y se arma solo b.Token.read: el plan reusa el nombre pelado, pero no es de b
        saved += CaptureConfig("b.Token", "read")
        val r = handlers.resolveCaptureHooks("com.x", sid, "b.Token.read", listOf("cap.Token.read"))
        assertTrue("cap.Token.read" in r.names && "cap.Token.read" in r.unverified)
        // sin config ni ganchos instalados conocidos, solo queda el nombre pelado por defecto: no verificable
        assertEquals(setOf("cap.Foo.bar", "capp.Foo.bar"), handlers.resolveCaptureHooks("com.x", sid, "c.Foo.bar").unverified)
        // un config SIN firma ya se instala con sufijo-hash: verificado, y su diff por defecto funciona
        val own = handlers.resolveCaptureHooks("com.x", sid, "b.Token.read")
        assertTrue(own.unverified.isEmpty() && own.names.single().matches(Regex("cap[.]Token[.]read[.]h[0-9a-f]{16}")))
        // con sufijo-hash que casa el plan de la clase: verificado
        saved += CaptureConfig("a.Token", "read")
        val planned = handlers.captureHookNames("com.x", sid, "b.Token.read").single()
        assertTrue(CaptureConfig.SUFFIX.containsMatchIn(planned))
        assertTrue(handlers.resolveCaptureHooks("com.x", sid, "b.Token.read", listOf(planned)).unverified.isEmpty())
    }

    @Test fun laxMatchFindsHookByObfuscatedClassFragmentOrRealSubstring() {
        map = Deobfuscator(com.lordmacu.inspector.mapping.R8Mapping.parse("okio.RealBufferedSink -> com.x.values\$4a71ead1:\n    void write(int) -> a\n".reader()))
        saved += CaptureConfig("okio.RealBufferedSink", "write")
        val hook = CaptureConfig("okio.RealBufferedSink", "write").hookName()
        val other = "cap.Otro.metodo.h0123456789abcdef"
        val inst = listOf(hook, other)
        val byObf = handlers.resolveCaptureHooks("com.x", sid, "values\$4a71ead1", inst, laxMatch = true)
        assertTrue(hook in byObf.names && other !in byObf.names)
        val byReal = handlers.resolveCaptureHooks("com.x", sid, "BufferedSink", inst, laxMatch = true)
        assertTrue(hook in byReal.names && other !in byReal.names)
    }

    @Test fun legacySuffixHookIsListedButUnverified() {
        val legacy = "cap.Sesion.iniciar_" + CaptureConfig.shortHash("com.x.Sesion|iniciar|*")
        val cur = CaptureConfig("com.x.Sesion", "iniciar").hookName()
        store.appendBatch(sid, listOf(
            CaptureStoreTest.def(1, legacy), CaptureStoreTest.def(2, cur),
            CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-old"), id = 1), CaptureStoreTest.hook(2, CaptureStoreTest.copy("tk-new"), id = 2),
        ))
        saved += CaptureConfig("com.x.Sesion", "iniciar")
        val j = JSONObject(run("captures com.x --method com.x.Sesion.iniciar"))
        assertEquals(2, j.getInt("count"))  // el legacy sigue visible
        assertEquals(listOf(legacy), (0 until j.getJSONArray("unverifiedHooks").length()).map { j.getJSONArray("unverifiedHooks").getString(it) })  // y no verificado; el .h16 sí
        assertEquals(1, JSONObject(run("captures com.x --method com.x.Sesion.iniciar --text tk-old")).getInt("count"))  // la búsqueda también
    }

    @Test fun legacyDiscoveryMatchesOnlyTheRecomputedHash() {
        val literal = "cap.Token.read_ffffff"  // método llamado literalmente read_ffffff, grabado pelado en una sesión vieja
        val real = "cap.Token.read_" + CaptureConfig.shortHash("a.Token|read|()V")
        assertTrue(CaptureConfig.shortHash("a.Token|read|*") != "ffffff" && CaptureConfig.shortHash("a.Token|read|()V") != "ffffff")
        val sigs = mapOf(literal to setOf("()V"), real to setOf("()V"))
        val r = handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(literal, real)) { sigs }
        assertTrue(literal !in r.names)                      // (a) otro método: ni listado
        assertTrue(real in r.names && real in r.unverified)  // (b) legacy real: listado pero no verificado
        // (c) el formato actual sigue verificado
        val cur = CaptureConfig("a.Token", "read").hookName(); saved += CaptureConfig("a.Token", "read")
        val r2 = handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(literal, real, cur)) { sigs }
        assertTrue(cur in r2.names && cur !in r2.unverified && literal !in r2.names)
    }

    private fun hookWithSig(id: Int, sig: String) = AgentMessage.Hook(
        1, 1, id, 1, 0, listOf(com.lordmacu.inspector.wire.WireValue.IntV(0), com.lordmacu.inspector.wire.WireValue.IntV(0), com.lordmacu.inspector.wire.WireValue.Str(sig, false)) + CaptureStoreTest.copy("v").let { listOf(com.lordmacu.inspector.wire.WireValue.Bytes(it, false, it.size.toLong())) },
    )

    // resolver de producción: el descriptor crudo `La/b;` se muestra como `Lcom/x/Real;`
    private val mapped = object : NameResolver by NameResolver.Raw {
        override fun cls(sig: String) = if (sig == "La/b;") "com.x.Real" else NameResolver.Raw.cls(sig)
    }

    @Test fun legacyPredicateHookUnderMappingIsFoundByRawDescriptor() {
        val raw = "(La/b;)V"
        val pred = "capp.Token.read_" + CaptureConfig.shortHash("a.Token|read|$raw")   // el agente dio el descriptor crudo
        store.appendBatch(sid, listOf(CaptureStoreTest.def(8, pred), hookWithSig(8, raw)))
        val repo = CaptureRepo(store, sid, mapped)
        val sigs = repo.recordedSigs(listOf(pred))
        assertEquals(setOf(raw, "(Lcom/x/Real;)V"), sigs.getValue(pred))  // crudo Y real, por el camino de producción
        val r = handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(pred)) { repo.recordedSigs(it) }
        assertTrue(pred in r.names && pred in r.unverified)
        assertTrue(repo.recordedSigs(emptyList()).isEmpty())
    }

    @Test fun legacyPointHookWithMappedDescriptorDoesNotMatchAnotherMethod() {
        val raw = "(La/b;)V"
        // `cap.` puntual: su hash se calculó con el descriptor REAL de otro método; el crudo daría un falso candidato de a.Token.read
        val point = "cap.Token.read_" + CaptureConfig.shortHash("a.Token|read|$raw")
        store.appendBatch(sid, listOf(CaptureStoreTest.def(9, point), hookWithSig(9, raw)))
        val repo = CaptureRepo(store, sid, mapped)
        assertEquals(setOf("(Lcom/x/Real;)V"), repo.recordedSigs(listOf(point)).getValue(point))
        val r = handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(point)) { repo.recordedSigs(it) }
        assertTrue(point !in r.names)
    }

    @Test fun signatureScanOnlyRunsForLegacyCandidates() {
        var scans = 0
        val cur = CaptureConfig("a.Token", "read").hookName()
        handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(cur, "cap.Token.read")) { scans++; emptyMap() }
        assertEquals(0, scans)  // solo `.h16` y pelados: no se toca la sesión
        handlers.resolveCaptureHooks("com.x", sid, "a.Token.read", listOf(cur, "cap.Token.read_0a1b2c")) { scans++; emptyMap() }
        assertEquals(1, scans)
    }

    @Test fun sameMethodInDifferentClassesNeverCrossVerifies() {
        // mismo nombre simple y método (wildcard): solo el hash de clave las separa; es SHA-256 de 64 bits, no hashCode() de 24
        val a = CaptureConfig("p.one.Token", "read"); val b = CaptureConfig("p.two.Token", "read")
        assertTrue(a.hookName() != b.hookName() && CaptureConfig.SUFFIX.containsMatchIn(a.hookName()))
        // sesión con el gancho de A instalado; hoy solo está armada B: lo de A no se atribuye a B como verificado
        saved += b
        val r = handlers.resolveCaptureHooks("com.x", sid, "p.two.Token.read", listOf(a.hookName(), b.hookName()))
        assertEquals(setOf(a.hookName()), r.unverified)
        assertTrue(b.hookName() in r.names && b.hookName() !in r.unverified)
    }

    @Test fun methodNamedLikeAHashDoesNotImitateTheMarkedSuffix() {
        // un método llamado como un hash pelado (`read_2a45bf`) no produce un nombre con marca ni un pelado verificable
        val odd = CaptureConfig("a.Token", "read_2a45bf")
        assertTrue(odd.baseName().matches(Regex("cap[.]Token[.]read_2a45bf")))
        assertTrue(!CaptureConfig.SUFFIX.containsMatchIn(odd.baseName()))
        assertTrue(CaptureConfig.SUFFIX.containsMatchIn(odd.hookName()))
        // y un nombre actual de otra clase/método nunca es igual a un pelado
        saved += odd
        val r = handlers.resolveCaptureHooks("com.x", sid, "a.Token.read_2a45bf", listOf("cap.Token.read_2a45bf"))
        assertEquals(setOf("cap.Token.read_2a45bf"), r.unverified)
    }

    @Test fun newHookIsSentLiveAndReportedActive() {
        liveOn()
        val j = JSONObject(run("capture com.x com.x.Sesion.iniciar"))
        assertEquals("now", j.getString("applied"))
        assertEquals(1, added.size)
        assertEquals("instalada", j.getString("state"))
        live = live!!.copy(captures = mapOf(CaptureConfig("com.x.Sesion", "iniciar").hookName() to CaptureLive(0, stored = 3)))
        val k = JSONObject(run("capture com.x com.x.Sesion.iniciar --depth 4"))  // ya existe: solo se guarda
        assertEquals("relaunch", k.getString("applied"))
        assertEquals("activa", k.getJSONArray("hooks").getJSONObject(0).getString("state"))
        assertEquals(4, k.getJSONArray("hooks").getJSONObject(0).getInt("omitted"))  // contador de capture_hooks
        assertEquals(1, added.size)
    }

    @Test fun offAndRejectedSendAreSavedOnly() {
        liveOn()
        assertEquals("relaunch", JSONObject(run("capture com.x com.x.A.m --off")).getString("applied"))
        assertTrue(added.isEmpty())
        accept = false
        val j = JSONObject(run("capture com.x com.x.B.n"))
        assertEquals("relaunch", j.getString("applied"))
        assertEquals("guardada (se aplica al relanzar la app)", j.getString("state"))
        assertEquals(2, saved.size)
    }

    @Test fun capturesFilterByMethodIncludingOverloadSuffix() {
        saved += CaptureConfig("com.x.Sesion", "iniciar", "(I)V"); saved += CaptureConfig("com.x.Sesion", "iniciar", "()V")
        val n1 = saved[0].hookName(); val n2 = saved[1].hookName()
        store.appendBatch(sid, listOf(
            CaptureStoreTest.def(1, n1), CaptureStoreTest.def(2, n2), CaptureStoreTest.def(3, "cap.Otra.m"),
            CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-1"), id = 1), CaptureStoreTest.hook(2, CaptureStoreTest.copy("tk-2"), id = 2),
            CaptureStoreTest.hook(3, CaptureStoreTest.copy("tk-3"), id = 3),
        ))
        val j = JSONObject(run("captures com.x --method com.x.Sesion.iniciar"))
        assertEquals(2, j.getInt("count"))
        assertEquals(1, JSONObject(run("captures com.x --method com.x.Sesion.iniciar --text tk-2 --limit 1")).getInt("count"))
        hookRows = hookRows + CaptureHookCounts(3, "cap.Otra.m", 0, 0)  // sin config, el gancho se resuelve por los de la sesión
        assertEquals(1, JSONObject(run("captures com.x --text tk- --method com.x.Otra.m")).getInt("count"))
        assertEquals(3, JSONObject(run("captures com.x")).getInt("count"))
    }

    @Test fun captureOpsGroupsByInstanceAndCapsSteps() {
        val th = CaptureStoreTest.copy("x", step = "this")
        val rows = ArrayList<AgentMessage>(listOf(CaptureStoreTest.def(1, "cap.Sesion.iniciar"), CaptureStoreTest.def(2, "cap.Otra.m")))
        repeat(60) { rows += CaptureStoreTest.hook(it + 1L, th, id = 1, phase = 0) }
        rows += CaptureStoreTest.hook(100, th, id = 2, phase = 0)
        store.appendBatch(sid, rows)
        val j = JSONObject(run("capture-ops com.x"))
        assertEquals(1, j.getInt("count"))  // la misma instancia (hash 1) de clase com.x.Token, aunque sean dos ganchos
        val op = j.getJSONArray("ops").getJSONObject(0)
        assertEquals(50, op.getJSONArray("steps").length()); assertEquals(11, op.getInt("moreSteps"))
        assertEquals(1, JSONObject(run("capture-ops com.x --method com.x.Otra.m")).getJSONArray("ops").getJSONObject(0).getJSONArray("steps").length())
        assertEquals(0, JSONObject(run("capture-ops com.x --after 999")).getInt("count"))
    }

    @Test fun capturesMethodFindsOrphanHooksAndNoMatchIsEmpty() {
        hookRows = listOf(CaptureHookCounts(1, "capp.a.b_0f0f0f", 0, 0), CaptureHookCounts(2, "cap.Otra.m", 0, 0))
        store.appendBatch(sid, listOf(
            CaptureStoreTest.def(1, "capp.a.b_0f0f0f"), CaptureStoreTest.def(2, "cap.Otra.m"),
            CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-1"), id = 1), CaptureStoreTest.hook(2, CaptureStoreTest.copy("tk-2"), id = 2),
        ))
        assertEquals(1, JSONObject(run("captures com.x --method b")).getInt("count"))          // solo el método, gancho capp. sin config
        assertEquals(1, JSONObject(run("captures com.x --method capp.a.b_0f0f0f")).getInt("count"))  // nombre pegado de las filas
        assertEquals(0, JSONObject(run("captures com.x --method nada")).getInt("count"))        // sin match: 0 filas, no todas
        saved += CaptureConfig("com.x.Otra", "m")                                               // la config exacta tiene prioridad
        assertEquals(1, JSONObject(run("captures com.x --method com.x.Otra.m")).getInt("count"))
    }

    @Test fun captureGetUnknownIdAndClosedSession() {
        store.appendBatch(sid, listOf(CaptureStoreTest.def(), CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-7f3a"))))
        store.closeSession(sid, 10, 0)  // sesión cerrada: las capturas se consultan igual
        assertTrue(err("capture-get com.x 99").contains("no existe la captura 99"))
        assertTrue(run("capture-get com.x 1").contains("tk-7f3a"))
        assertEquals(1, JSONObject(run("captures com.x --text tk-7f3a")).getInt("count"))
    }

    @Test fun predicateDryRunListsMatchesCountComplete() {
        classList = AgentMessage.ClassList(0, true, 70, 300, listOf(
            ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("a", "(I)[B"), ClassMember("z", "()[B"))),
            ClassInfo("Lc/b;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("b", "(Ljava/lang/String;)[B"))),
            ClassInfo("Lc/c;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("c", "(II)[B"))),
        ))
        val j = JSONObject(run("capture com.x --returns [B --in-app"))
        assertEquals(70, j.getInt("matched"))
        val ms = j.getJSONArray("methods")
        assertEquals(3, ms.length())  // el 0-arg (z) fuera
        assertEquals("c.a", ms.getJSONObject(0).getString("class")); assertEquals("a", ms.getJSONObject(0).getString("method")); assertEquals("(I)[B", ms.getJSONObject(0).getString("sig"))
        assertEquals(listOf(Triple("[B", 0, 500)), classCalls)
        assertTrue(saved.isEmpty() && added.isEmpty())  // dry-run: no guarda ni arma
    }

    private fun pageOf(n: Int, truncated: Boolean = false, total: Int = n) = AgentMessage.ClassList(0, truncated, total, total, (1..n).map {
        ClassInfo("Lc/k$it;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("m", "(I)[B")))
    })

    @Test fun predicateArmCapsAt64AndPinsOverload() {
        liveOn()
        classList = pageOf(65)
        val msg = err("capture com.x --returns [B --in-app --arm")
        assertTrue(msg, msg.contains("64") && msg.contains("65"))
        assertTrue(saved.isEmpty() && added.isEmpty())  // no arma nada, ni parcial
        classList = pageOf(2)
        val j = JSONObject(run("capture com.x --returns [B --in-app --arm"))
        assertEquals(2, j.getInt("matched")); assertEquals(2, j.getJSONArray("armed").length()); assertEquals("now", j.getString("applied"))
        assertEquals(listOf(Triple("[B", 0, 500), Triple("[B", 0, 500)), classCalls)  // (dos llamadas: 65 y 2) armar siempre pide from=0,max=500
        assertEquals(2, saved.size); assertEquals(2, added.size)
        added.forEach {
            assertEquals("(I)[B", it.realSig); assertTrue(it.predicate); assertEquals(5, it.perSec); assertEquals(5, it.burst)
            assertTrue(it.hookName(), it.hookName().startsWith("capp."))
        }
        assertEquals("c.k1", added[0].realClass)
    }

    @Test fun predicateDryRunCapsListedMethods() {
        classList = pageOf(200)
        val j = JSONObject(run("capture com.x --returns [B --in-app"))
        assertEquals(200, j.getInt("matched")); assertEquals(150, j.getInt("listed")); assertTrue(j.getBoolean("listTruncated"))
        assertEquals(150, j.getJSONArray("methods").length())
        classList = pageOf(3)
        assertFalse(JSONObject(run("capture com.x --returns [B --in-app")).getBoolean("listTruncated"))
    }

    private fun cls(n: Int, prefix: String) = (1..n).map { ClassInfo("L$prefix$it;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("m", "(I)[B"))) }

    @Test fun predicateArmWalksTruncatedPagesFollowingScannedTo() {
        liveOn()
        pager = { from -> when (from) {
            0 -> AgentMessage.ClassList(0, true, 90, 40, cls(2, "a/"))
            40 -> AgentMessage.ClassList(0, true, 50, 80, cls(1, "b/"))
            else -> AgentMessage.ClassList(0, false, 10, 90, cls(1, "c/"))
        } }
        val j = JSONObject(run("capture com.x --returns [B --in-app --arm --from 7 --max 3"))  // from/max se ignoran al armar
        assertEquals(4, j.getInt("matched")); assertEquals(4, saved.size)
        assertEquals(listOf(Triple("[B", 0, 500), Triple("[B", 40, 500), Triple("[B", 80, 500)), classCalls)
    }

    @Test fun predicateArmRefusesEarlyOverCapAndOnNoProgress() {
        pager = { from -> AgentMessage.ClassList(0, true, 999, from + 10, cls(40, "p$from/")) }
        val msg = err("capture com.x --returns [B --in-app --arm")
        assertTrue(msg, msg.contains("64")); assertEquals(2, classCalls.size)  // 80 > 64 tras la 2ª página: no sigue
        assertTrue(saved.isEmpty())
        classCalls.clear()
        pager = { AgentMessage.ClassList(0, true, 9, 0, cls(1, "q/")) }  // scannedTo no avanza
        assertTrue(err("capture com.x --returns [B --in-app --arm").contains("no avanza"))
        assertEquals(1, classCalls.size); assertTrue(saved.isEmpty())
    }

    @Test fun predicateArmReplacesPreviousPredicateSetKeepsPlainOnes() {
        liveOn()
        saved += CaptureConfig("com.x.Plain", "p")
        classList = pageOf(3)
        assertEquals(0, JSONObject(run("capture com.x --returns [B --in-app --arm")).getInt("replaced"))
        classList = AgentMessage.ClassList(0, false, 2, 2, cls(2, "z/"))
        val j = JSONObject(run("capture com.x --returns [B --in-app --arm"))
        assertEquals(3, j.getInt("replaced"))
        assertEquals(3, saved.size)  // Plain + 2 nuevas
        assertEquals(1, saved.count { !it.predicate }); assertTrue(saved.filter { it.predicate }.all { it.realClass.startsWith("z.") })
    }

    @Test fun predicateArmDeduplicatesMethodsRepeatedAcrossPages() {
        liveOn()
        pager = { from -> when (from) {
            0 -> AgentMessage.ClassList(0, true, 90, 40, cls(2, "a/"))
            else -> AgentMessage.ClassList(0, false, 10, 90, cls(2, "a/") + cls(1, "b/"))  // a/1 y a/2 repetidas (cargaron durante el recorrido)
        } }
        val j = JSONObject(run("capture com.x --returns [B --in-app --arm"))
        assertEquals(3, j.getInt("matched")); assertEquals(3, j.getJSONArray("armed").length()); assertEquals(3, saved.size)
    }

    @Test fun predicateArmReplacingPreviousSetWithLiveSessionReportsRelaunch() {
        liveOn()
        classList = pageOf(3)
        assertEquals("now", JSONObject(run("capture com.x --returns [B --in-app --arm")).getString("applied"))  // nada que reemplazar
        classList = AgentMessage.ClassList(0, false, 2, 2, cls(2, "z/"))
        val j = JSONObject(run("capture com.x --returns [B --in-app --arm"))
        assertEquals(3, j.getInt("replaced"))
        assertEquals("relaunch", j.getString("applied"))  // los 3 ganchos viejos siguen vivos hasta relanzar
    }

    @Test fun predicateArmForwardsNoStack() {
        classList = pageOf(2)
        run("capture com.x --returns [B --in-app --arm --no-stack")
        assertTrue(saved.isNotEmpty() && saved.all { it.predicate && !it.stack })
        run("capture com.x --returns [B --in-app --arm")
        assertTrue(saved.all { it.predicate && it.stack })
        assertEquals(QueryRequest.CapturePredicate("com.x", "[B", true, true, 0, 500, stack = false), QueryProtocol.parse("capture com.x --returns [B --in-app --arm --no-stack"))
    }

    @Test fun predicateRearmAfterOffReportsRelaunch() {
        liveOn()
        classList = pageOf(2)
        assertEquals("now", JSONObject(run("capture com.x --returns [B --in-app --arm")).getString("applied"))
        saved.replaceAll { it.copy(on = false) }
        assertEquals("relaunch", JSONObject(run("capture com.x --returns [B --in-app --arm")).getString("applied"))  // clave ya guardada cambió: nada se manda
        assertTrue(saved.all { it.on })
    }

    @Test fun predicateSkipsConstructorsAndInitializers() {
        classList = AgentMessage.ClassList(0, false, 1, 1, listOf(
            ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("<init>", "(I)[B"), ClassMember("<clinit>", "(I)[B"), ClassMember("ok", "(I)[B"))),
        ))
        assertEquals(1, JSONObject(run("capture com.x --returns [B --in-app")).getInt("matched"))
    }

    @Test fun predicateDryRunNotTruncatedCountsArmableMethods() {
        classList = AgentMessage.ClassList(0, false, 9, 9, listOf(
            ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("a", "(I)[B"), ClassMember("z", "()[B"))),
        ))
        assertEquals(1, JSONObject(run("capture com.x --returns [B --in-app --from 3 --max 20")).getInt("matched"))
        assertEquals(Triple("[B", 3, 20), classCalls.single())
    }

    @Test fun declaresDryRunKeepsNoArgMethodsAndReportsNatives() {
        classList = AgentMessage.ClassList(0, false, 1, 1, listOf(
            ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("run", "()V"), ClassMember("run", "(I)V"))),
        ), 3)
        val j = JSONObject(run("capture com.x --declares run --in-app"))
        assertEquals(2, j.getInt("matched")); assertEquals(2, j.getJSONArray("methods").length())  // el () se conserva
        assertEquals(3, j.getInt("nativeSkipped"))
        assertEquals(listOf(3), classModes); assertEquals(Triple("run", 0, 500), classCalls.single())
        assertTrue(saved.isEmpty())
    }

    @Test fun declaresArmOver64RejectsAndReplacesReturnsSet() {
        liveOn()
        classList = pageOf(65)
        assertTrue(err("capture com.x --declares m --in-app --arm").contains("64"))
        assertTrue(saved.isEmpty() && added.isEmpty())
        classList = pageOf(2)
        run("capture com.x --returns [B --in-app --arm")
        assertEquals(2, saved.size)
        classList = AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("Lz/q;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("m", "()V")))), 1)
        val j = JSONObject(run("capture com.x --declares m --in-app --arm"))
        assertEquals(2, j.getInt("replaced")); assertEquals(1, j.getInt("nativeSkipped"))  // un solo conjunto de predicado
        assertEquals("z.q", saved.single().realClass); assertEquals("()V", saved.single().realSig); assertTrue(saved.single().predicate)
    }

    @Test fun captureNotAvailableSuggestsCandidates() {
        liveOn(); stateOnAdd = 2
        classList = AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("Ldos/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("mk", "(Ljava/lang/String;)J")))))
        val j = JSONObject(run("capture com.x uno.a.mk"))
        assertEquals("no disponible", j.getString("state"))
        val c = j.getJSONArray("candidates").getJSONObject(0)
        assertEquals("dos.a", c.getString("class")); assertEquals("(Ljava/lang/String;)J", c.getString("sig"))
        assertTrue(j.getString("hint").contains("capture --declares mk --in-app"))
        assertEquals(listOf(3), classModes); assertEquals(Triple("mk", 0, 20), classCalls.single())
    }

    @Test fun captureNotAvailableWithoutCandidatesSaysNative() {
        liveOn(); stateOnAdd = 2
        val j = JSONObject(run("capture com.x uno.a.mk"))
        assertEquals(0, j.getJSONArray("candidates").length())
        assertTrue(j.getString("hint").contains("native_hook"))
    }

    @Test fun captureInstalledHasNoCandidates() {
        liveOn()
        assertFalse(JSONObject(run("capture com.x uno.a.mk")).has("candidates"))
        assertTrue(classCalls.isEmpty())
    }

    @Test fun capturesMethodMatchesExactHookNotPrefix() {
        hookRows = listOf(CaptureHookCounts(1, "cap.Foo.m", 0, 0), CaptureHookCounts(2, "cap.Foo.m_extra", 0, 0))
        store.appendBatch(sid, listOf(
            CaptureStoreTest.def(1, "cap.Foo.m"), CaptureStoreTest.def(2, "cap.Foo.m_extra"),
            CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-1"), id = 1), CaptureStoreTest.hook(2, CaptureStoreTest.copy("tk-2"), id = 2),
        ))
        assertEquals(1, JSONObject(run("captures com.x --method cap.Foo.m")).getInt("count"))  // sin LIKE: m_extra no entra
    }

    @Test fun declaresDryRunReturnsScannedToAndArmCountsNativesOnce() {
        classList = AgentMessage.ClassList(0, true, 5, 300, listOf(ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("m", "(I)V")))), 2)
        assertEquals(300, JSONObject(run("capture com.x --declares m --in-app")).getInt("scannedTo"))
        pager = { from -> when (from) {
            0 -> AgentMessage.ClassList(0, true, 3, 40, cls(1, "a/"), 2)   // el agente cuenta los nativos de todo el recorrido desde `from`
            40 -> AgentMessage.ClassList(0, false, 2, 90, cls(1, "b/"), 1)  // ... y el segundo recorrido repite el nativo posterior
            else -> error("página inesperada $from")
        } }
        assertEquals(2, JSONObject(run("capture com.x --declares m --in-app --arm")).getInt("nativeSkipped"))
    }

    @Test fun captureCandidatesUseRuntimeNamesFromMapping() {
        liveOn(); stateOnAdd = 2
        map = Deobfuscator(com.lordmacu.inspector.mapping.R8Mapping.parse("com.fx.Foo -> a.b:\n    void sign() -> b\n".reader()))
        classList = AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("Lc/d;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("b", "(I)V")))))
        val j = JSONObject(run("capture com.x com.fx.Foo.sign"))
        assertEquals(Triple("b", 0, 20), classCalls.single())  // consulta el nombre runtime, no `sign`
        assertEquals("c.d", j.getJSONArray("candidates").getJSONObject(0).getString("class"))
        assertTrue(j.getString("hint").startsWith("a.b no declara b"))
        classCalls.clear(); saved.clear()
        classList = AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("La/b;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("b", "(I)V")))))
        assertFalse(JSONObject(run("capture com.x com.fx.Foo.sign")).has("candidates"))  // la clase runtime sí lo declara
    }

    @Test fun captureCandidatesTruncatedDoesNotDenyDeclaration() {
        liveOn(); stateOnAdd = 2
        classList = AgentMessage.ClassList(0, true, 90, 40, listOf(ClassInfo("Ldos/a;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("mk", "(I)V")))))
        val h = JSONObject(run("capture com.x uno.a.mk")).getString("hint")
        assertFalse(h, h.contains("no declara")); assertTrue(h.contains("capture --declares mk --in-app"))
    }

    @Test fun captureChecksEveryRuntimeTargetOfAnOverloadedMethod() {
        liveOn(); stateOnAdd = 2
        map = Deobfuscator(com.lordmacu.inspector.mapping.R8Mapping.parse("com.fx.Foo -> a.b:\n    void sign(int) -> b\n    void sign(java.lang.String) -> c\n".reader()))
        byQuery = { q -> if (q == "b") AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("La/b;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("b", "(I)V")))))
            else AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("Lz/y;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("c", "(Ljava/lang/String;)V"))))) }
        val j = JSONObject(run("capture com.x com.fx.Foo.sign"))
        assertEquals("z.y", j.getJSONArray("candidates").getJSONObject(0).getString("class"))  // el overload `c` falta aunque `b` exista
        assertTrue(j.getString("hint").startsWith("a.b no declara c"))
    }

    @Test fun capturesMethodIncludesHashVariantsOfConfiguredHookButNotOthers() {
        saved += CaptureConfig("com.x.Foo", "m")  // config wildcard: cap.Foo.m
        hookRows = listOf(CaptureHookCounts(1, "cap.Foo.m_ab12cd", 0, 0), CaptureHookCounts(2, "cap.Foo.m_extra", 0, 0))
        store.appendBatch(sid, listOf(
            CaptureStoreTest.def(1, "cap.Foo.m_ab12cd"), CaptureStoreTest.def(2, "cap.Foo.m_extra"),
            CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-1"), id = 1), CaptureStoreTest.hook(2, CaptureStoreTest.copy("tk-2"), id = 2),
        ))
        assertEquals(1, JSONObject(run("captures com.x --method com.x.Foo.m")).getInt("count"))  // la variante con hash, no m_extra
    }

    @Test fun declaresDryRunCutListGivesNoCursor() {
        classList = pageOf(200, truncated = true)
        val cut = JSONObject(run("capture com.x --declares m --in-app"))
        assertTrue(cut.getBoolean("listTruncated")); assertTrue(cut.isNull("scannedTo")); assertTrue(cut.getString("hint").contains("--max"))
        classList = AgentMessage.ClassList(0, true, 9, 77, cls(2, "w/"))
        assertEquals(77, JSONObject(run("capture com.x --declares m --in-app")).getInt("scannedTo"))
    }

    @Test fun declaresDryRunSingleHugeClassKeepsCursor() {
        classList = AgentMessage.ClassList(0, true, 9, 55, listOf(ClassInfo("Lc/a;", "Ljava/lang/Object;", emptyList(), (1..200).map { _ -> ClassMember("m", "(I)V") })))
        val j = JSONObject(run("capture com.x --declares m --in-app --max 1"))
        assertTrue(j.getBoolean("listTruncated")); assertEquals(55, j.getInt("scannedTo"))  // solo se recorta la cola de la única clase
        assertTrue(j.getString("hint").contains("SALTA"))  // y se avisa de que --from salta firmas
    }

    @Test fun captureDefinitiveAbsenceBeatsPartialCandidate() {
        liveOn(); stateOnAdd = 2
        map = Deobfuscator(com.lordmacu.inspector.mapping.R8Mapping.parse("com.fx.Foo -> a.b:\n    void sign(int) -> b\n    void sign(java.lang.String) -> c\n".reader()))
        byQuery = { q -> if (q == "b") AgentMessage.ClassList(0, true, 90, 40, listOf(ClassInfo("Lz/y;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("b", "(I)V")))))
            else AgentMessage.ClassList(0, false, 1, 1, listOf(ClassInfo("Lz/x;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("c", "(Ljava/lang/String;)V"))))) }
        assertTrue(JSONObject(run("capture com.x com.fx.Foo.sign")).getString("hint").startsWith("a.b no declara c"))
    }

    @Test fun capturesMethodExcludesHooksOwnedByAnotherConfiguredMethod() {
        saved += CaptureConfig("com.x.Foo", "m")
        val other = CaptureConfig("com.y.Foo", "m", "(I)V"); saved += other
        hookRows = listOf(CaptureHookCounts(1, other.hookName(), 0, 0))
        store.appendBatch(sid, listOf(CaptureStoreTest.def(1, other.hookName()), CaptureStoreTest.hook(1, CaptureStoreTest.copy("tk-1"), id = 1)))
        assertEquals(0, JSONObject(run("captures com.x --method com.x.Foo.m")).getInt("count"))
        assertEquals(1, JSONObject(run("captures com.x --method com.y.Foo.m")).getInt("count"))
    }

    @Test fun captureDiagnosisStopsAtSharedDeadlineAndKeepsPartial() {
        liveOn(); stateOnAdd = 2
        map = Deobfuscator(com.lordmacu.inspector.mapping.R8Mapping.parse("com.fx.Foo -> a.b:\n    void sign(int) -> b\n    void sign(java.lang.String) -> c\n".reader()))
        byQuery = { q -> if (q == "b") AgentMessage.ClassList(0, true, 90, 40, listOf(ClassInfo("Lz/y;", "Ljava/lang/Object;", emptyList(), listOf(ClassMember("b", "(I)V")))))
            else { Thread.sleep(400); android.os.SystemClock.sleep(13_000); Thread.sleep(60_000); AgentMessage.ClassList(0, false, 0, 0, emptyList()) } }  // el segundo destino se atasca
        val t0 = System.currentTimeMillis()
        val j = JSONObject(run("capture com.x com.fx.Foo.sign"))
        assertTrue("tardó " + (System.currentTimeMillis() - t0), System.currentTimeMillis() - t0 < 6_000)  // el salto de reloj ocurre YA en la espera: el bucle lo ve en <1 s; un único get de 12 s reales fallaría
        assertTrue(j.getString("hint").contains("lista parcial"))  // el parcial ya hallado se devuelve
    }
}
