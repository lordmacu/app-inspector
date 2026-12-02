package com.lordmacu.inspector.analysis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.AnalysisSchema
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Hook
import com.lordmacu.inspector.wire.AgentMessage.HookDef
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** La base es la v4 vigente (SCHEMA_VERSION no se sube en este carril): se le aplica `upgrade` a mano. */
@RunWith(RobolectricTestRunner::class)
class AnalysisSchemaTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun upgradeFromV4Idempotent() {
        val s = SessionStore(ctx, "com.test.schema")
        val id = s.openSession("1", 1, 1)
        s.appendBatch(
            id,
            listOf(
                HookDef(1, "log", "log.d"), Enter(1, 1, 0, 1, listOf(WireValue.Str("abc", false))),
                Hook(2, 1, 1, 0, 0, listOf(WireValue.Str("def", false))),
            ),
        )
        val db = s.writableDatabase
        AnalysisSchema.upgrade(db); AnalysisSchema.upgrade(db)
        fun n(t: String) = db.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getLong(0) }
        assertEquals(1, n("events")); assertEquals(1, n("hooks")); assertEquals(1, n("sessions"))
        for (t in listOf("net_x", "async_edges", "prof_methods", "prof_nodes", "prof_jank")) assertEquals(0, n(t))
        db.rawQuery("SELECT ana_event_seq, ana_hook_seq, prof_done FROM sessions", null).use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getLong(0) + it.getLong(1) + it.getLong(2))
        }
    }

    @Test fun valFtsCreatedPerSession() {
        val db = SessionStore(ctx, "com.test.schema2").writableDatabase
        assertEquals("val_fts_1", AnalysisSchema.ensureValFts(db, 1))
        assertEquals("val_fts_2", AnalysisSchema.ensureValFts(db, 2))
        AnalysisSchema.ensureValFts(db, 1)  // idempotente
        val n = db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('val_fts_1','val_fts_2')", null)
            .use { it.moveToFirst(); it.getLong(0) }
        assertEquals(2, n)
    }
}
