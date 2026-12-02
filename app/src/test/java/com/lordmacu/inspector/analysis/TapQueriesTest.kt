package com.lordmacu.inspector.analysis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Exit
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TapQueriesTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val ms = 1_000_000L
    private fun store() = SessionStore(ctx, "com.test.tq").also { it.indexObjects = false }

    @Test fun detailIncludesOrigenTokenOnEachThread() = runBlocking {
        val st = store(); val id = st.openSession("1", 100, 1)
        st.appendBatch(id, listOf(
            AgentMessage.ThreadName(100, "main"), AgentMessage.ThreadName(200, "fx-handler"), AgentMessage.ThreadName(300, "otro"),
            AgentMessage.MethodDef(1, "Lcom/fx/Origen;", "token", "()V"),
            AgentMessage.HookDef(1, "ui", "ui.click"),
            AgentMessage.Hook(1000 * ms, 100, 1, 0, 0, listOf(WireValue.Obj("Lcom/x/Btn;", 1), WireValue.Obj("Lcom/fx/analisis/AlTocar;", 2), WireValue.IntV(0))),
            Enter(1001 * ms, 100, 0, 1, emptyList()), Exit(1005 * ms, 100, 0, 1, false, WireValue.Null),
            Enter(1020 * ms, 200, 0, 1, emptyList()), Exit(1080 * ms, 200, 0, 1, false, WireValue.Null),
            Enter(1030 * ms, 300, 0, 1, emptyList()), Exit(1040 * ms, 300, 0, 1, false, WireValue.Null),
        ))
        st.analysisIndexer(id).ensureIndexed()
        st.writableDatabase.execSQL("INSERT INTO async_edges VALUES($id,'msg',7,100,${1002 * ms},200,${1020 * ms},${1090 * ms})")
        val taps = TapQueries.taps(st, id)
        assertEquals(1, taps.size); assertEquals(TapKind.CLICK, taps[0].kind); assertEquals("com.fx.analisis.AlTocar", taps[0].listener)
        val d = TapQueries.run(st, id, 0, NameResolver.Raw)
        assertFalse(d.run.approximate)
        assertEquals(listOf(100, 200), d.threads.map { it.tid })
        assertEquals("Handler", d.threads[1].via)
        for (t in d.threads) assertTrue("${t.tid}", t.methods.any { it.name == "com.fx.Origen.token" })
        assertEquals(listOf(300), d.others.map { it.tid })
        assertEquals(2, d.others[0].events)
    }
}
