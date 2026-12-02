package com.lordmacu.inspector.ui.bubble

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TraceFeedRangeTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun store(n: Int): Pair<SessionStore, Long> {
        val s = SessionStore(ctx, "com.range.test")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(id, listOf<AgentMessage>(AgentMessage.MethodDef(1, "La;", "m", "()V")) + (1..n).map { AgentMessage.Enter(it.toLong(), 1, 0, 1, emptyList()) })
        return s to id
    }

    @Test fun rangeLimitsPagesAndDisablesFollow() = runBlocking {
        val (s, id) = store(1500)
        val feed = TraceFeed(s, id, 100L..1300L)
        assertFalse(feed.follow.value)
        feed.loadInitial()
        // la primera página es la cola del rango, nunca pasa de su final
        assertEquals(1300L, feed.rows.value.last().seq)
        assertEquals(1300L - 500 + 1, feed.rows.value.first().seq)
        feed.loadOlder(); feed.loadOlder(); feed.loadOlder()
        // ni baja de su inicio
        assertEquals(100L, feed.rows.value.first().seq)
        assertEquals(1201, feed.rows.value.size)
        assertTrue(feed.rows.value.all { it.seq in 100L..1300L })
        // sin rango sigue como antes
        assertTrue(TraceFeed(s, id).follow.value)
    }
}
