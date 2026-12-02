package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.R8Mapping
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ObjectQueriesTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val opened = ArrayList<SessionStore>()
    @After fun close() { opened.forEach { runCatching { it.close() } } }

    private val tok = { h: Int -> WireValue.Obj("Lcom/fx/Token;", h) }
    private val defs = listOf(
        AgentMessage.MethodDef(1, "Lcom/fx/Steps;", "parse", "()Lcom/fx/Token;"),
        AgentMessage.MethodDef(2, "Lcom/fx/Steps;", "transform", "(Lcom/fx/Token;I)V"),
    )

    private fun store(pkg: String, vararg msgs: AgentMessage): Pair<SessionStore, Long> {
        val s = SessionStore(ctx, pkg).also { it.indexObjects = false; opened += it }
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, defs + msgs.toList())
        runBlocking { s.ensureIndexed(id, 1_000_000) }
        return s to id
    }

    private fun chain(h: Int = 7) = arrayOf<AgentMessage>(
        AgentMessage.Enter(10, 1, 0, 1, emptyList()),
        AgentMessage.Exit(20, 1, 0, 1, false, tok(h)),
        AgentMessage.Enter(30, 1, 0, 2, listOf(tok(h), WireValue.IntV(3))),
    )

    @Test fun fixtureChainTwoOccurrences() {
        val (s, id) = store("com.oq.chain", *chain())
        val o = ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 50, NameResolver.Raw)
        assertEquals(listOf("← retorno de Steps.parse", "→ arg0 de Steps.transform"), o.map { it.label })
        assertEquals(listOf(20L, 30L), o.map { it.ts })
    }

    @Test fun sameHashOtherClassFilteredOut() {
        val (s, id) = store("com.oq.cls", *chain(), AgentMessage.Exit(40, 1, 0, 1, false, WireValue.Obj("Lcom/fx/Other;", 7)))
        assertEquals(3, ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 50, NameResolver.Raw).size)
        assertEquals(2, ObjectQueries.occurrences(s, id, 7, "Lcom/fx/Token;", Long.MIN_VALUE, 50, NameResolver.Raw).size)
    }

    @Test fun traceAndHooksMergedByTs() {
        val (s, id) = store(
            "com.oq.merge",
            AgentMessage.HookDef(1, "net", "tls"),
            AgentMessage.Exit(20, 1, 0, 1, false, tok(7)),
            AgentMessage.Hook(10, 1, 1, 0, 7L, emptyList()),
            AgentMessage.Hook(30, 1, 1, 0, 0, listOf(tok(7))),
        )
        val o = ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 50, NameResolver.Raw)
        assertEquals(listOf(10L, 20L, 30L), o.map { it.ts })
        assertEquals(listOf(1, 0, 1), o.map { it.src })
    }

    @Test fun paginationByTs() {
        val msgs = (1..10).map { AgentMessage.Exit(it * 10L, 1, 0, 1, false, tok(7)) } + AgentMessage.Exit(100, 1, 0, 1, false, tok(7))
        val (s, id) = store("com.oq.page", *msgs.toTypedArray())
        val p1 = ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 4, NameResolver.Raw)
        val p2 = ObjectQueries.occurrences(s, id, 7, null, p1.last().ts, 4, NameResolver.Raw)
        val p3 = ObjectQueries.occurrences(s, id, 7, null, p2.last().ts, 4, NameResolver.Raw)
        assertEquals(listOf(10L, 20, 30, 40), p1.map { it.ts })
        assertEquals(listOf(50L, 60, 70, 80), p2.map { it.ts })
        assertEquals(listOf(90L, 100, 100), p3.map { it.ts })  // el empate de ts=100 no se parte entre páginas
    }

    @Test fun firstReturnOfFindsToken() {
        val (s, id) = store("com.oq.first", *chain())
        assertEquals(tok(7), ObjectQueries.firstReturnOf(s, id, "com.fx.Steps.parse", NameResolver.Raw))
        assertNull(ObjectQueries.firstReturnOf(s, id, "com.fx.Steps.nope", NameResolver.Raw))
    }

    @Test fun firstReturnOfReportsCapInsteadOfNotFound() {
        val s0 = SessionStore(ctx, "com.oq.cap").also { it.indexObjects = false; opened += it }
        val id = s0.openSession("1", 1, 1)
        s0.appendBatch(id, listOf(AgentMessage.MethodDef(1, "Lcom/fx/Steps;", "parse", "()Lcom/fx/Token;")) +
            (1..60).map { AgentMessage.Exit(it.toLong(), 1, 0, 1, false, WireValue.Null) })
        try { ObjectQueries.firstReturnOf(s0, id, "com.fx.Steps.parse", NameResolver.Raw, cap = 50); fail() }
        catch (e: FirstReturnCapException) { assertEquals(50, e.scanned) }
    }

    @Test fun firstReturnOfTranslatesRealNameWithMapping() {
        val s0 = SessionStore(ctx, "com.oq.map").also { it.indexObjects = false; opened += it }
        val id = s0.openSession("1", 1, 1)
        s0.appendBatch(id, listOf(AgentMessage.MethodDef(1, "La/a;", "a", "()La/b;"), AgentMessage.Exit(5, 1, 0, 1, false, WireValue.Obj("La/b;", 9))))
        val d = Deobfuscator(R8Mapping.parse("com.fx.Steps -> a.a:\n    com.fx.Token parse() -> a\ncom.fx.Token -> a.b:\n".reader()))
        assertEquals(WireValue.Obj("La/b;", 9), ObjectQueries.firstReturnOf(s0, id, "com.fx.Steps.parse", NameResolver.of(d)))
        assertNull(ObjectQueries.firstReturnOf(s0, id, "com.fx.Steps.parse", NameResolver.Raw))
    }

    @Test fun summaryListsScreens() {
        val (s, id) = store("com.oq.sum", *chain())
        s.writableDatabase.execSQL("INSERT INTO screens VALUES($id,1,'ACTIVITY','com.fx.Main',1,NULL,0,25,1,2)")
        s.writableDatabase.execSQL("INSERT INTO screens VALUES($id,2,'ACTIVITY','com.fx.Other',2,NULL,100,NULL,5,NULL)")
        val sum = ObjectQueries.summary(s, id, 7, null, NameResolver.Raw)
        assertEquals(2L, sum.count)
        assertEquals(20L, sum.firstTs); assertEquals(30L, sum.lastTs)
        assertEquals("Lcom/fx/Token;", sum.classSig)
        assertEquals(listOf("com.fx.Main"), sum.screens)  // Main (0..15) no toca 20..30;
    }

    @Test fun tieAtPageBoundaryIsKeptWhole() {
        val msgs = listOf(10L, 20, 20, 20, 30).map { AgentMessage.Exit(it, 1, 0, 1, false, tok(7)) }
        val (s, id) = store("com.oq.tie", *msgs.toTypedArray())
        val p1 = ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 2, NameResolver.Raw)
        assertEquals(listOf(10L, 20, 20, 20), p1.map { it.ts })  // el empate de ts=20 llega completo en la página 1
        val p2 = ObjectQueries.occurrences(s, id, 7, null, p1.last().ts, 2, NameResolver.Raw)
        assertEquals(listOf(30L), p2.map { it.ts })
    }

    @Test fun sameTsOrderedBySrcThenSeq() {
        val (s, id) = store(
            "com.oq.srcseq",
            AgentMessage.HookDef(1, "net", "tls"),
            AgentMessage.Exit(20, 1, 0, 1, false, tok(7)),
            AgentMessage.Exit(20, 1, 0, 1, false, tok(7)),
            AgentMessage.Hook(20, 1, 1, 0, 7L, emptyList()),
            AgentMessage.Hook(20, 1, 1, 0, 7L, emptyList()),
        )
        val o = ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 50, NameResolver.Raw)
        assertEquals(listOf(0 to 1L, 0 to 2L, 1 to 1L, 1 to 2L), o.map { it.src to it.seq })
        val p1 = ObjectQueries.occurrences(s, id, 7, null, Long.MIN_VALUE, 1, NameResolver.Raw)
        assertEquals(4, p1.size)  // un solo ts: no se parte
    }
}
