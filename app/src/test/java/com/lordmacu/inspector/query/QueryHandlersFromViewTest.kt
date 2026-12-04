package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.StateLive
import com.lordmacu.inspector.state.FromView
import com.lordmacu.inspector.state.StateConfig
import com.lordmacu.inspector.state.StateWatch
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueryHandlersFromViewTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var cfg = StateConfig(watches = (1..32).map { StateWatch("a.B.f$it") })
    private val host = object : QueryHandlers.StateHost {
        override fun config(pkg: String) = cfg
        override fun save(pkg: String, c: StateConfig): Int { cfg = c; return 0 }
        override fun live(pkg: String): LiveSession? = null
        override fun mapping(pkg: String, sessionId: Long): Deobfuscator? = null
        override suspend fun watchNow(pkg: String, w: StateWatch): StateLive? = null
        override suspend fun unwatchNow(pkg: String, key: String) = true
        override suspend fun frameworksNow(pkg: String, on: Boolean): String? = null
    }
    private val handlers = QueryHandlers(ctx, snapshotter = { null })

    @Test fun capAndValidationFailuresGoToSkippedWithReason() {
        val (ok, skipped) = handlers.armCandidates(host, "com.x", listOf("a.B.f1", "a.B.nuevo", "sinpunto"))
        assertEquals(listOf("a.B.f1"), ok)  // ya estaba: reemplaza, no cuenta contra el tope
        assertEquals(listOf("a.B.nuevo", "sinpunto"), skipped.map { it.first })
        assertEquals(true, skipped[0].second.contains("máx. 32"))
        assertEquals(true, skipped[1].second.contains("Clase.campo"))
        val j = FromView.json(FromView.Result(1, emptyList(), false), ok, skipped, null, null)
        assertEquals(true, j.contains("\"skipped\":[{\"id\":\"a.B.nuevo\""))
    }

    @Test fun agentRejectedWatchIsSkippedNotWatched() {
        cfg = StateConfig()
        val h = object : QueryHandlers.StateHost by host {
            override fun live(pkg: String) = LiveSession("com.x", 5, 0, 0, true, com.lordmacu.inspector.service.SessionState.RECORDING)
            override suspend fun watchNow(pkg: String, w: StateWatch) = StateLive(null, "Campo no encontrado")
        }
        val (ok, skipped) = handlers.armCandidates(h, "com.x", listOf("a.B.c"))
        assertEquals(emptyList<String>(), ok)
        assertEquals(listOf("a.B.c" to "Campo no encontrado"), skipped)
    }
}
