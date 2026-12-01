package com.lordmacu.inspector.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppsSessionsLoadTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun tooNewStoreShowsMessageOnItsRowAndOthersLoad() {
        SessionStore(ctx, "com.new.db").also { it.openSession("1", 1, 1); it.writableDatabase.version = 99; it.close() }
        SessionStore(ctx, "com.ok.db").also { it.openSession("1", 2, 2); it.close() }
        val r = loadSessionsFor(setOf("com.new.db", "com.ok.db")) { SessionStore(ctx, it) }
        assertTrue(r.sessions.getValue("com.new.db").isEmpty())
        assertEquals(1, r.sessions.getValue("com.ok.db").size)
        assertEquals(setOf("com.new.db"), r.errors.keys)
        assertTrue(r.errors.getValue("com.new.db").contains("esta base la creó una versión más nueva del Inspector"))
    }
}
