package com.lordmacu.inspector.ui.inspect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.store.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UiMarkWriterTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val store = SessionStore(ctx, "com.x")
    private val sid = store.openSession("1", 1, 0)
    private val liveMap = mapOf("com.x" to LiveSession("com.x", sid, 0, 0, true))
    private fun mark(ts: Long) = UiMark(ts, 1, "Button")

    @Test fun noLiveSessionWritesNothing() = runTest {
        val w = UiMarkWriter(backgroundScope, { store }, { emptyMap() })
        assertFalse(w.offer("com.x", mark(1)))
        advanceTimeBy(600); runCurrent()
        assertTrue(store.marks(sid, 0, 10).isEmpty())
    }

    @Test fun nonRecordingOrUnopenedSessionsAreIgnored() = runTest {
        for (l in listOf(
            LiveSession("com.x", 0, 0, 0, false, SessionState.STARTING),
            LiveSession("com.x", sid, 0, 0, false, SessionState.ENDED),
            LiveSession("com.x", sid, 0, 0, false, SessionState.DISCONNECTED),
        )) assertFalse(UiMarkWriter(backgroundScope, { store }, { mapOf("com.x" to l) }).offer("com.x", mark(1)))
    }

    @Test fun fullChannelDropsAndCounts() = runTest {
        val w = UiMarkWriter(backgroundScope, { store }, { liveMap }, capacity = 2)
        // el lote de 250 ms no ha corrido: la tercera y la cuarta se descartan
        assertEquals(listOf(true, true, false, false), (1..4).map { w.offer("com.x", mark(it.toLong())) })
        assertEquals(2L, w.dropped.value)
    }

    @Test fun batchesEvery250ms() = runTest {
        val w = UiMarkWriter(backgroundScope, { store }, { liveMap })
        assertTrue(w.offer("com.x", mark(1))); assertTrue(w.offer("com.x", mark(2)))
        advanceTimeBy(249); runCurrent()
        assertTrue(store.marks(sid, 0, 10).isEmpty())  // todavía no hay lote
        advanceTimeBy(2); runCurrent()
        assertEquals(listOf(1L, 2L), store.marks(sid, 0, 10).map { it.second.ts })
    }

    @Test fun cancelFlushesPendingMarks() = runTest {
        val job = Job()
        val w = UiMarkWriter(CoroutineScope(job + StandardTestDispatcher(testScheduler)), { store }, { liveMap })
        runCurrent()
        assertTrue(w.offer("com.x", mark(7)))
        job.cancel(); runCurrent()
        assertEquals(listOf(7L), store.marks(sid, 0, 10).map { it.second.ts })
    }
}
