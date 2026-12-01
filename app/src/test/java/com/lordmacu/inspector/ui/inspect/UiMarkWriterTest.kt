package com.lordmacu.inspector.ui.inspect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.store.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UiMarkWriterTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val job = Job()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private val store = SessionStore(ctx, "com.x")
    private val sid = store.openSession("1", 1, 0)
    private val liveMap = mapOf("com.x" to LiveSession("com.x", sid, 0, 0, true))
    private fun mark(ts: Long) = UiMark(ts, 1, "Button")

    @After fun tearDown() { job.cancel() }

    @Test fun noLiveSessionWritesNothing() {
        val w = UiMarkWriter(scope, { store }, { emptyMap() })
        assertFalse(w.offer("com.x", mark(1)))
        Thread.sleep(600)
        assertTrue(store.marks(sid, 0, 10).isEmpty())
    }

    @Test fun fullChannelDropsAndCounts() {
        val w = UiMarkWriter(scope, { store }, { liveMap }, capacity = 2)
        // el lote de 250 ms no ha corrido aún: la tercera y la cuarta se descartan
        val r = (1..4).map { w.offer("com.x", mark(it.toLong())) }
        assertEquals(listOf(true, true, false, false), r)
        assertEquals(2L, w.dropped.value)
    }

    @Test fun batchesEvery250ms() {
        val w = UiMarkWriter(scope, { store }, { liveMap })
        assertTrue(w.offer("com.x", mark(1))); assertTrue(w.offer("com.x", mark(2)))
        assertTrue(store.marks(sid, 0, 10).isEmpty())  // todavía no hay lote
        Thread.sleep(700)
        assertEquals(listOf(1L, 2L), store.marks(sid, 0, 10).map { it.second.ts })
    }
}
