package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FollowHandlerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val handlers = QueryHandlers(ctx, snapshotter = { null })
    private lateinit var store: SessionStore
    @After fun close() { if (::store.isInitialized) store.close() }

    private fun setup(): Long {
        store = SessionStore(ctx, "com.fh.test").also { it.indexObjects = false }
        val id = store.openSession("1", 1, 1)
        store.appendBatch(id, listOf(
            AgentMessage.MethodDef(1, "Lcom/fx/Steps;", "parse", "()Lcom/fx/Token;"),
            AgentMessage.Exit(20, 1, 0, 1, false, WireValue.Obj("Lcom/fx/Token;", 7)),
        ))
        return id
    }

    @Test fun methodNotFoundGivesSpanishError() {
        val id = setup()
        try { handlers.followJson(store, id, NameResolver.Raw, null, "com.fx.Steps.nope"); fail() }
        catch (e: QueryException) { assertTrue(e.message!!.startsWith("no se encontró")) }
    }

    @Test fun deletedSessionGivesError() {
        val id = setup()
        store.delete(id)
        try { handlers.followJson(store, id, NameResolver.Raw, 7, null); fail() }
        catch (e: QueryException) { assertTrue(e.message!!.contains("ya no existe")) }
    }

    @Test fun findsByMethodAndReportsCount() {
        val id = setup()
        val j = String(handlers.followJson(store, id, NameResolver.Raw, null, "com.fx.Steps.parse"))
        assertTrue(j, j.startsWith("{\"sessionId\":$id,") && j.contains("\"count\":1") && j.contains("\"truncated\":false") && j.contains("\"hash\":7"))
    }
}
