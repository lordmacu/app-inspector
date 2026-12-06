package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TraceQueryTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    // key 1 = Lcom/a/Net;.send, 2 = Lcom/a/Db;.query_all, 3 = La/a;.b (ofuscado de Helper.work)
    private fun store(n: Int = 30, tidOf: (Int) -> Int = { 1 + it % 2 }): Pair<SessionStore, Long> {
        val s = SessionStore(ctx, "com.query.test")
        val id = s.openSession("1", 1, 1)
        val defs = listOf(
            AgentMessage.MethodDef(1, "Lcom/a/Net;", "send", "()V"),
            AgentMessage.MethodDef(2, "Lcom/a/Db;", "query_all", "()V"),
            AgentMessage.MethodDef(3, "La/a;", "b", "()V"),
        )
        s.appendBatch(id, defs + (1..n).map { AgentMessage.Enter(it.toLong(), tidOf(it), 0, 1L + it % 3, emptyList()) })
        return s to id
    }

    private fun seqs(s: SessionStore, id: Long, q: TraceQuery, d: com.lordmacu.inspector.mapping.Deobfuscator? = null, after: Long = 0, limit: Int = 1000) = runBlocking {
        TraceSearch.page(s, id, q, TraceSearch.keysMatching(s, id, q, d), after, limit, budgetMs = Long.MAX_VALUE).rows.map { it.seq }
    }

    private fun keys(s: SessionStore, id: Long, q: TraceQuery, d: com.lordmacu.inspector.mapping.Deobfuscator?) = runBlocking { TraceSearch.keysMatching(s, id, q, d) }

    @Test fun textMatchesClassOrMethod() {
        val (s, id) = store()
        assertEquals(setOf(1L), keys(s, id, TraceQuery("net"), null))
        assertEquals(setOf(2L), keys(s, id, TraceQuery("QUERY"), null))
        assertNull(keys(s, id, TraceQuery(" "), null))
    }

    private fun reKeys(s: SessionStore, id: Long, re: String, d: com.lordmacu.inspector.mapping.Deobfuscator? = null) =
        runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), d, Regex(re, RegexOption.IGNORE_CASE)) }!!

    @Test fun regexMatchesClassDotMethodAnchored() {
        val (s, id) = store()
        assertEquals(setOf(1L), reKeys(s, id, "^com\\.a\\.Net\\.send$"))
        assertEquals(setOf(1L, 2L), reKeys(s, id, "^com\\.a\\.(net|db)\\."))
        assertTrue(reKeys(s, id, "^Net").isEmpty())
    }

    @Test fun regexMatchesRealNameWithMapping() {
        val (s, id) = store()
        assertTrue(reKeys(s, id, "Helper\\.work").isEmpty())
        assertEquals(setOf(3L), reKeys(s, id, "Helper\\.work", deob()))
    }

    @Test fun regexRespectsDeadline() {
        val (s, id) = store()
        try {
            runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), null, Regex("net"), deadlineMs = 0) }
            org.junit.Assert.fail("debía vencer")
        } catch (e: SearchTimeout) { /* ok */ }
    }

    @Test fun costlyRegexStartedInsideBudgetIsInterrupted() {
        val s = SessionStore(ctx, "com.query.redos")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(
            AgentMessage.MethodDef(1, "L" + "x".repeat(40) + "b;", "send", "()V"),
            AgentMessage.Enter(1, 1, 0, 1, emptyList()),
        ))
        val t0 = System.currentTimeMillis()
        try {
            runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), null, Regex("(.*x){25}y"), deadlineMs = t0 + 300) }
            org.junit.Assert.fail("debía vencer")
        } catch (e: SearchTimeout) { /* ok */ }
        assertTrue("tardó ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 5_000)
    }

    @Test fun concurrentCostlyRegexesAreBoundedByWorkerSlots() {
        val s = SessionStore(ctx, "com.query.slots")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(
            AgentMessage.MethodDef(1, "L" + "x".repeat(40) + "b;", "send", "()V"),
            AgentMessage.Enter(1, 1, 0, 1, emptyList()),
        ))
        val re = Regex("(.*x){25}y")
        val threads = (1..TraceSearch.MAX_REGEX_WORKERS).map {
            Thread { try { runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), null, re, System.currentTimeMillis() + 3_000) } } catch (_: SearchTimeout) {} }.also { t -> t.start() }
        }
        val t0 = System.currentTimeMillis()
        while (TraceSearch.liveRegexWorkers.get() < TraceSearch.MAX_REGEX_WORKERS && System.currentTimeMillis() - t0 < 2_000) Thread.sleep(5)
        assertEquals(TraceSearch.MAX_REGEX_WORKERS, TraceSearch.liveRegexWorkers.get())
        try {
            runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), null, re, System.currentTimeMillis() + 3_000) }
            org.junit.Assert.fail("debía rechazarse")
        } catch (e: SearchBusy) { /* ok */ }
        assertTrue(TraceSearch.liveRegexWorkers.get() <= TraceSearch.MAX_REGEX_WORKERS)
        threads.forEach { it.join(10_000) }
        // cuando los workers salen, las plazas se liberan
        val t1 = System.currentTimeMillis()
        while (TraceSearch.liveRegexWorkers.get() > 0 && System.currentTimeMillis() - t1 < 5_000) Thread.sleep(5)
        assertEquals(0, TraceSearch.liveRegexWorkers.get())
    }

    @Test fun literalMatchNeedsNoRegexSlot() {
        val (s, id) = store()
        val before = TraceSearch.liveRegexWorkers.get()
        assertEquals(setOf(1L), runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), null, null, literal = "NET.send") })  // cruza clase.método
        assertEquals(setOf(3L), runBlocking { TraceSearch.keysMatching(s, id, TraceQuery(), deob(), null, literal = "Helper.work") })
        assertEquals(before, TraceSearch.liveRegexWorkers.get())
    }

    @Test fun overloadsAreTwoKeys() {
        val s = SessionStore(ctx, "com.query.overload")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf(
            AgentMessage.MethodDef(1, "Lcom/a/Net;", "send", "(Ljava/lang/String;)V"),
            AgentMessage.MethodDef(2, "Lcom/a/Net;", "send", "([B)V"),
            AgentMessage.Enter(1, 1, 0, 1, emptyList()), AgentMessage.Enter(2, 1, 0, 2, emptyList()),
        ))
        assertEquals(setOf(1L, 2L), reKeys(s, id, "Net\\.send"))
    }

    @Test fun underscoreIsNotWildcard() {
        val (s, id) = store()
        assertEquals(setOf(2L), keys(s, id, TraceQuery("y_a"), null))
        assertTrue(keys(s, id, TraceQuery("yxa"), null)!!.isEmpty())
        assertTrue(keys(s, id, TraceQuery("%"), null)!!.isEmpty())
    }

    @Test fun realNameFindsObfuscatedKey() {
        val (s, id) = store()
        assertTrue(keys(s, id, TraceQuery("work"), null)!!.isEmpty())
        assertEquals(setOf(3L), keys(s, id, TraceQuery("work"), deob()))
        assertEquals(setOf(3L), keys(s, id, TraceQuery("Helper"), deob()))
    }

    @Test fun threadFilter() {
        val (s, id) = store()
        val r = seqs(s, id, TraceQuery(tids = setOf(2)))
        assertEquals((1..30).filter { 1 + it % 2 == 2 }.map { it.toLong() }, r)
    }

    @Test fun screenRangeFilter() {
        val (s, id) = store()
        assertEquals((10L..15L).toList(), seqs(s, id, TraceQuery(seqRange = 10L..15L)))
    }

    @Test fun combinedFilters() {
        val (s, id) = store()
        // key 1 => it%3==0; hilo 2 => it impar
        val r = seqs(s, id, TraceQuery("net", setOf(2), 1L..20L))
        assertEquals((1..20).filter { it % 3 == 0 && it % 2 == 1 }.map { it.toLong() }, r)
    }

    @Test fun paginationAfterSeq() {
        val (s, id) = store(5000)
        val q = TraceQuery(tids = setOf(1))
        val p1 = seqs(s, id, q, limit = 100)
        val p2 = seqs(s, id, q, after = p1.last(), limit = 100)
        assertEquals(100, p1.size)
        assertTrue(p2.first() > p1.last() && p2.size == 100)
        // texto: cruza varios bloques de 2 000 hasta juntar el límite (key 2 => it%3==1)
        assertEquals((1..5000).count { it % 3 == 1 }, seqs(s, id, TraceQuery("db"), limit = 5000).size)
    }

    @Test fun cancelStopsBetweenBlocks() {
        val (s, id) = store(6000)
        var done = false
        runBlocking {
            val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                TraceSearch.page(s, id, TraceQuery("zzz-nada"), emptySet(), 0, 10); done = true
            }
            job.cancel(); job.join()
        }
        assertTrue(!done)
    }

    @Test fun resumeFromCursorHasNoDuplicatesNorGaps() = runBlocking {
        val (s, id) = store(7000)
        val q = TraceQuery("db", setOf(1, 2))
        val keys = TraceSearch.keysMatching(s, id, q, null)
        val all = TraceSearch.page(s, id, q, keys, 0, 100_000, budgetMs = Long.MAX_VALUE).rows.map { it.seq }
        val got = ArrayList<Long>(); var cur = 0L; var guard = 0
        while (guard++ < 100) {
            val p = TraceSearch.page(s, id, q, keys, cur, 300, budgetMs = 0)  // un bloque por pasada
            got += p.rows.map { it.seq }; cur = p.scannedUpTo
            if (p.done) break
        }
        assertEquals(all, got)
        assertEquals(all.size, got.toSet().size)
    }

    @Test fun inlinedCalleeFromOtherClassAndDottedText() {
        val (s, id) = store()
        assertEquals(setOf(3L), keys(s, id, TraceQuery("other"), deob()))
        assertEquals(setOf(1L), keys(s, id, TraceQuery("com.a.Net"), null))
    }

    @Test fun stepReportsErrorInsteadOfThrowing() = runBlocking {
        val (s, id) = store()
        val run = TraceSearchRun(s, id, TraceQuery("net"), null)
        val ok = run.step(SearchState())
        assertNull(ok.error); assertTrue(ok.done); assertEquals(10, ok.rows.size)
        s.writableDatabase.execSQL("DROP TABLE events")
        val bad = TraceSearchRun(s, id, TraceQuery("net"), null).step(SearchState())
        assertTrue(bad.error!!.startsWith("No se pudo buscar"))
    }
}
