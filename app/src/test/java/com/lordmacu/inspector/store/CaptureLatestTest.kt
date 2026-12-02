package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.capture.CaptureRepo
import com.lordmacu.inspector.ui.NameResolver
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CaptureLatestTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun latestIsNewestFirstFilteredAndCapped() {
        val st = SessionStore(ctx, "com.cap.latest").also { it.indexObjects = false }
        val id = st.openSession("1", 1, 1)
        st.appendBatch(
            id,
            listOf(CaptureStoreTest.def(1, "cap.A.a"), CaptureStoreTest.def(2, "cap.B.b")) +
                (1..5).map { CaptureStoreTest.hook(it.toLong(), CaptureStoreTest.copy("v$it"), id = if (it % 2 == 0) 2 else 1) },
        )
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), repo.latest().map { it.id })
        assertEquals(listOf(5L, 3L), repo.latest("cap.A.a", 2).map { it.id })
        assertEquals(listOf(5L), repo.latest(null, 1).map { it.id })
    }
}
