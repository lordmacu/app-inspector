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
        TraceSearch.page(s, id, q, TraceSearch.keysMatching(s, id, q, d), after, limit).map { it.seq }
    }

    @Test fun textMatchesClassOrMethod() {
        val (s, id) = store()
        assertEquals(setOf(1L), TraceSearch.keysMatching(s, id, TraceQuery("net"), null))
        assertEquals(setOf(2L), TraceSearch.keysMatching(s, id, TraceQuery("QUERY"), null))
        assertNull(TraceSearch.keysMatching(s, id, TraceQuery(" "), null))
    }

    @Test fun underscoreIsNotWildcard() {
        val (s, id) = store()
        assertEquals(setOf(2L), TraceSearch.keysMatching(s, id, TraceQuery("y_a"), null))
        assertTrue(TraceSearch.keysMatching(s, id, TraceQuery("yxa"), null)!!.isEmpty())
        assertTrue(TraceSearch.keysMatching(s, id, TraceQuery("%"), null)!!.isEmpty())
    }

    @Test fun realNameFindsObfuscatedKey() {
        val (s, id) = store()
        assertTrue(TraceSearch.keysMatching(s, id, TraceQuery("work"), null)!!.isEmpty())
        assertEquals(setOf(3L), TraceSearch.keysMatching(s, id, TraceQuery("work"), deob()))
        assertEquals(setOf(3L), TraceSearch.keysMatching(s, id, TraceQuery("Helper"), deob()))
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
}
