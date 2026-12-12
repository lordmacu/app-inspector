package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.intervene.BpConfig
import com.lordmacu.inspector.memory.NativeHookConfig
import com.lordmacu.inspector.store.InspectorSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith

/** Task 2 de la Ronda 5: `native-hook set` y `bp set` guardan el spec aunque no haya sesión viva (se arma al relanzar). */
@RunWith(RobolectricTestRunner::class)
class QueryHandlersPrearmTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val pkg = "com.x.app"
    private val nhooks = ArrayList<NativeHookConfig>()
    private val bps = ArrayList<BpConfig>()

    private val handlers = object : QueryHandlers(ctx, snapshotter = { null }) {
        override fun liveRecording(pkg: String) = null  // nunca hay sesión viva: todo queda guardado
        override fun nativeHookConfigs(pkg: String) = nhooks.toList()
        override fun saveNativeHookConfigs(pkg: String, list: List<NativeHookConfig>): Int { nhooks.clear(); nhooks += list.take(8); return (list.size - 8).coerceAtLeast(0) }
        override fun bpConfigs(pkg: String) = bps.toList()
        override fun saveBpConfigs(pkg: String, list: List<BpConfig>): Int { bps.clear(); bps += list.take(64); return (list.size - 64).coerceAtLeast(0) }
    }

    private fun mem(line: String) = JSONObject(handlers.memory(QueryProtocol.parse(line) as QueryRequest.MemoryQuery).toString(Charsets.UTF_8))
    private fun bp(line: String) = JSONObject(handlers.bp(QueryProtocol.parse(line) as QueryRequest.Bp).toString(Charsets.UTF_8))

    @Test fun nativeHookSetSavesWhenThereIsNoLiveSession() {
        runBlocking { InspectorSettings.getInstance(ctx).setIntervene(pkg, true) }
        val r = mem("native-hook $pkg set libcrypto.so SHA256_Update --dump x1:64")
        assertEquals("relaunch", r.getString("applied"))
        assertEquals(JSONObject.NULL, r.get("id"))
        assertEquals(listOf(NativeHookConfig("libcrypto.so", "SHA256_Update", "x1:64")), nhooks)

        mem("native-hook $pkg set libcrypto.so SHA256_Update --dump x1:128")  // misma clave: reemplaza
        assertEquals(listOf(NativeHookConfig("libcrypto.so", "SHA256_Update", "x1:128")), nhooks)

        mem("native-hook $pkg clear all")
        assertTrue(nhooks.isEmpty())
    }

    @Test fun nativeHookSetWithoutIntervenePermissionIsRejectedAndSavesNothing() {
        runBlocking { InspectorSettings.getInstance(ctx).setIntervene(pkg, false) }
        val threw = runCatching { mem("native-hook $pkg set libcrypto.so SHA256_Update") }.exceptionOrNull()
        assertTrue(threw is QueryException)
        assertTrue(nhooks.isEmpty())
    }

    @Test fun setsAtTheCapAreRejectedInsteadOfSilentlyDropped() {
        runBlocking { InspectorSettings.getInstance(ctx).setIntervene(pkg, true) }
        (1..8).forEach { mem("native-hook $pkg set libcrypto.so f$it") }
        assertTrue(runCatching { mem("native-hook $pkg set libcrypto.so nuevo") }.exceptionOrNull() is QueryException)
        assertEquals(8, nhooks.size); assertTrue(nhooks.none { it.loc == "nuevo" })
        mem("native-hook $pkg set libcrypto.so f1 --dump x1:8")  // clave existente: reemplaza aunque esté lleno
        assertEquals("x1:8", nhooks.first { it.loc == "f1" }.dump)
        (1..64).forEach { bp("bp $pkg set com.x.A.m$it") }
        assertTrue(runCatching { bp("bp $pkg set com.x.A.nuevo") }.exceptionOrNull() is QueryException)
        assertEquals(64, bps.size)
    }

    @Test fun liveSetThatFailsToArmSavesNothing() {
        runBlocking { InspectorSettings.getInstance(ctx).setIntervene(pkg, true) }
        val live = object : QueryHandlers(ctx, snapshotter = { null }) {
            override fun liveRecording(pkg: String) = com.lordmacu.inspector.service.LiveSession(pkg, 1, 0, 0, false)
            override fun nativeHookConfigs(pkg: String) = nhooks.toList()
            override fun saveNativeHookConfigs(pkg: String, list: List<NativeHookConfig>): Int { nhooks.clear(); nhooks += list; return 0 }
            override fun bpConfigs(pkg: String) = bps.toList()
            override fun saveBpConfigs(pkg: String, list: List<BpConfig>): Int { bps.clear(); bps += list; return 0 }
            override fun memoryRepo(pkg: String): Pair<com.lordmacu.inspector.memory.MemoryRepo, Long> = throw QueryException("sin conexión")
            override fun ivResolve(pkg: String, method: String, sig: String?): com.lordmacu.inspector.intervene.ResolvedMethod = throw QueryException("no resuelto")
        }
        assertTrue(runCatching { live.memory(QueryProtocol.parse("native-hook $pkg set libcrypto.so SHA256_Update") as QueryRequest.MemoryQuery) }.exceptionOrNull() is QueryException)
        assertTrue(runCatching { live.bp(QueryProtocol.parse("bp $pkg set com.x.Auth.login") as QueryRequest.Bp) }.exceptionOrNull() is QueryException)
        assertTrue(nhooks.isEmpty()); assertTrue(bps.isEmpty())
    }

    @Test fun bpSetSavesWhenThereIsNoLiveSession() {
        val r = bp("bp $pkg set com.x.Auth.login --once --main --timeout 20")
        assertEquals("relaunch", r.getString("applied"))
        assertEquals(JSONObject.NULL, r.get("id"))
        assertEquals(listOf(BpConfig("com.x.Auth.login", null, -1, once = true, main = true, timeoutS = 20)), bps)

        bp("bp $pkg set com.x.Auth.login --timeout 5")  // misma clave (método+firma+línea): reemplaza
        assertEquals(listOf(BpConfig("com.x.Auth.login", null, -1, once = false, main = false, timeoutS = 5)), bps)

        bp("bp $pkg clear all")
        assertTrue(bps.isEmpty())
    }

    @Test fun bpSetWithActionAndNoLiveSessionIsRejected() {
        // G3/F3: una acción automática exige sesión viva (el spec guardado no la lleva); sin sesión se rechaza, no se guarda.
        runBlocking { InspectorSettings.getInstance(ctx).setIntervene(pkg, true) }
        assertTrue(runCatching { bp("bp $pkg set com.x.Auth.login --action force-return:true") }.exceptionOrNull() is QueryException)
        assertTrue(bps.isEmpty())
        // Un bp sin acción sigue guardándose como "relaunch" sin sesión viva.
        assertEquals("relaunch", bp("bp $pkg set com.x.Auth.login").getString("applied"))
    }
}
