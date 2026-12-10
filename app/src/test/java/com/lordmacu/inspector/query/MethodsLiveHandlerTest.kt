package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MethodsLiveHandlerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val handlers = QueryHandlers(ctx, snapshotter = { null })
    private lateinit var store: SessionStore
    @After fun close() { if (::store.isInitialized) store.close() }

    private fun open(): Long {
        store = SessionStore(ctx, "com.ml.test").also { it.indexObjects = false }
        return store.openSession("1", 1, 1)
    }

    private fun info(id: Long) = store.sessions().first { it.id == id }

    @Test fun listsMethodsAndPagesByCursor() {
        val id = open()
        store.appendBatch(id, listOf(
            AgentMessage.MethodDef(10, "La;", "m1", "()V"),
            AgentMessage.MethodDef(20, "Lb;", "m2", "(I)V"),
        ))
        val j = String(handlers.methodsLiveJson(store, info(id), 0, 200))
        assertTrue(j, j.startsWith("{\"sessionId\":$id,\"live\":true,") && j.contains("\"name\":\"m1\"") && j.contains("\"name\":\"m2\""))
        val next = Regex("\"next\":(\\d+)").find(j)!!.groupValues[1].toLong()
        val j2 = String(handlers.methodsLiveJson(store, info(id), next, 200))  // desde el cursor: nada nuevo
        assertTrue(j2, j2.contains("\"methods\":[]") && !j2.contains("\"hint\""))
    }

    @Test fun emptyLiveSessionGivesHint() {
        val id = open()
        val j = String(handlers.methodsLiveJson(store, info(id), 0, 200))
        assertTrue(j, j.contains("\"methods\":[]") && j.contains("\"hint\":"))
    }

    @Test fun obfuscatedNamesPassThroughRaw() {
        val id = open()
        store.appendBatch(id, listOf(AgentMessage.MethodDef(1, "La;", "a", "()La;")))
        val j = String(handlers.methodsLiveJson(store, info(id), 0, 200))
        assertTrue(j, j.contains("{\"id\":1,\"class\":\"La;\",\"name\":\"a\",\"sig\":\"()La;\"}"))
    }
}
