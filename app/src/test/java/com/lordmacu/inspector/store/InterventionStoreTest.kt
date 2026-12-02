package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class InterventionStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private fun store(pkg: String) = SessionStore(ctx, pkg).also { it.indexObjects = false }

    @Test fun logRoundTrip() {
        val s = store("com.ivs.log"); val id = s.openSession("1", 1, 1)
        for (i in 1..5) InterventionStore.addLog(s, id, IvLogRow(i.toLong(), 10L * i, 2, 3, 4, 5L * i, "d$i"))
        assertEquals(listOf(3L, 4L), InterventionStore.log(s, id, 2, 2).map { it.seq })
        assertEquals(IvLogRow(1, 10, 2, 3, 4, 5, "d1"), InterventionStore.log(s, id, 0, 1).single())
        InterventionStore.addRule(s, id, 7, InterventionStore.KIND_RULE, "{}", 100)
        InterventionStore.addRule(s, id, 7, InterventionStore.KIND_RULE, "{\"b\":1}", 200)  // el id se reusa con otro created_ts
        InterventionStore.removeRule(s, id, 7, 300)
        val rows = InterventionStore.rules(s, id)
        assertEquals(2, rows.size); assertEquals(300L, rows[0].removedTs); assertEquals(300L, rows[1].removedTs)
        InterventionStore.addPark(s, id, IvParkRow(1, 2, 3, "main", 0, 50, 1000, 9, "[]", null, null))
        assertNull(InterventionStore.parks(s, id).single().resumedTs)
    }

    @Test fun deleteSessionCascades() {
        val s = store("com.ivs.del"); val id = s.openSession("1", 1, 1)
        InterventionStore.addLog(s, id, IvLogRow(1, 1, 1, 1, 1, 1, "x"))
        InterventionStore.addRule(s, id, 1, InterventionStore.KIND_BP, "{}", 1)
        InterventionStore.addPark(s, id, IvParkRow(1, 1, 1, "t", 0, 1, 1, 0, "[]", null, null))
        s.delete(id)
        assertEquals(0, InterventionStore.log(s, id, 0, 10).size + InterventionStore.rules(s, id).size + InterventionStore.parks(s, id).size)
    }
}
