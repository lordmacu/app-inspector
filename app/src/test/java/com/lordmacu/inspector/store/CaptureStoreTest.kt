package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.capture.CaptureRepo
import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CaptureStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private fun store(pkg: String) = SessionStore(ctx, pkg).also { it.indexObjects = false }

    companion object {
        private fun u32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        private fun s(t: String) = u32(t.length) + t.toByteArray()

        /** Copia de `ret` = objeto de [cls] con un campo `valor` String = [text] (mismo formato que la trama dorada del protocolo). */
        fun copy(text: String, cls: String = "Lcom/x/Token;", step: String = "ret", flags: Int = 0): ByteArray =
            byteArrayOf(1, flags.toByte()) + s(step) + byteArrayOf(0, 0) + byteArrayOf(9) + s(cls) + u32(1) + byteArrayOf(1, 0) +
                s(cls) + u32(1) + u32(-1) + byteArrayOf(1, 0) + s("valor") + s("Ljava/lang/String;") + byteArrayOf(-1, -1) + byteArrayOf(8, 0) + s(text)

        fun def(id: Int = 1, name: String = "cap.Sesion.iniciar") = AgentMessage.HookDef(id, "capture", name)

        /** HOOK de captura: omitidas, recortadas, firma y una copia por BYTES. */
        fun hook(ts: Long, vararg copies: ByteArray, id: Int = 1, phase: Int = 1, omitted: Int = 0) = AgentMessage.Hook(
            ts, 1, id, phase, 0,
            listOf(WireValue.IntV(omitted), WireValue.IntV(0), WireValue.Str("()V", false)) + copies.map { WireValue.Bytes(it, false, it.size.toLong()) },
        )
    }

    @Test fun searchFindsTokenText() {
        val st = store("com.cap.search"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def(), hook(1, copy("tk-7f3a")), hook(2, copy("otro"))))
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(1L), repo.search("tk-7f3a").map { it.id })
        assertEquals(listOf(1L), repo.search("TK-7F3A").map { it.id })
        assertEquals(listOf(1L), repo.search("7f3").map { it.id })
        assertTrue(repo.search("nada").isEmpty())
        assertEquals("Token", repo.get(1)!!.copies.single().nodes.single().classSig.substringAfterLast('.'))
    }

    @Test fun searchByRealClassNameAndRealOutput() {
        val st = store("com.cap.real"); val id = st.openSession("1", 1, 1)
        val names = NameResolver.of(deob("com.x.Token -> a.b:\n"))
        st.captureNames[id] = names
        st.appendBatch(id, listOf(def(), hook(1, copy("zzz", cls = "La/b;"))))
        val repo = CaptureRepo(st, id, names)
        assertEquals(1, repo.search("com.x.token").size) // nombre real indexado
        assertTrue(repo.search("a.b").isEmpty())
        assertEquals("com.x.Token", repo.get(1)!!.copies.single().nodes.single().classSig)
    }

    @Test fun captureFieldNamesAreTranslatedToReal() {
        val st = store("com.cap.fname"); val id = st.openSession("1", 1, 1)
        val d = deob("com.x.Token -> a.b:\n    java.lang.String token -> valor\n")
        st.appendBatch(id, listOf(def(), hook(1, copy("zzz", cls = "La/b;"))))
        val repo = CaptureRepo(st, id, NameResolver.of(d), d)
        assertEquals("token", repo.get(1)!!.copies.single().nodes.single().fields.single().name)
    }

    @Test fun listByMethodPaged() {
        val st = store("com.cap.list"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def(1, "cap.A.a"), def(2, "cap.B.b")) + (1..5).map { hook(it.toLong(), copy("v$it"), id = if (it % 2 == 0) 2 else 1) })
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(1L, 3L, 5L), repo.list("cap.A.a").map { it.id })
        assertEquals(listOf(2L, 3L), repo.list(null, afterId = 1, limit = 2).map { it.id })
        assertEquals(listOf(5L), repo.list(null, afterId = 4, limit = 10).map { it.id })
    }

    @Test fun truncatedCopyStillListed() {
        val st = store("com.cap.trunc"); val id = st.openSession("1", 1, 1)
        val cut = copy("tk-cortado").let { it.copyOf(it.size - 5) } // cortada en medio del último valor
        st.appendBatch(id, listOf(def(), hook(1, cut), hook(2, copy("ok", flags = 2), omitted = 4)))
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        val rows = repo.list()
        assertEquals(2, rows.size)
        assertEquals(1, rows[0].truncated)
        assertEquals(1, rows[1].truncated); assertEquals(2, rows[1].flags); assertEquals(4, rows[1].omitted)
        assertTrue(repo.get(1)!!.copies.single().truncated)
    }

    @Test fun deleteSessionCascades() {
        val st = store("com.cap.del"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def(), hook(1, copy("tk"))))
        st.delete(id)
        val n = { t: String -> st.readableDatabase.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); it.getInt(0) } }
        assertEquals(0, n("captures")); assertEquals(0, n("capture_text"))
    }

    @Test fun writeToDeletedSessionThrowsTyped() {
        val st = store("com.cap.gone"); val id = st.openSession("1", 1, 1)
        st.delete(id)
        try { st.appendBatch(id, listOf(def(), hook(1, copy("tk")))); fail() } catch (e: SessionDeletedException) { assertEquals(id, e.sessionId) }
    }

    @Test fun hookCountersPersistedFromSummaryAndSurviveClose() {
        val st = store("com.cap.counts"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def(), hook(1, copy("a"), omitted = 2)))
        st.appendBatch(id, listOf(AgentMessage.Hook(9, 1, 1, 0, 0, listOf(WireValue.IntV(448), WireValue.IntV(7)))))  // resumen de 1 s: sin copias
        val c = CaptureRepo(st, id, NameResolver.Raw).hookCounts().single()
        assertEquals("cap.Sesion.iniciar", c.name); assertEquals(448L, c.omitted); assertEquals(7L, c.trimmed)
        assertEquals(1, CaptureRepo(st, id, NameResolver.Raw).list().size)  // el resumen no es una captura
    }

    @Test fun defInEarlierBatchStillRoutesToCaptures() {
        val st = store("com.cap.late"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def()))
        st.appendBatch(id, listOf(hook(1, copy("tk"))))
        assertEquals(1, CaptureRepo(st, id, NameResolver.Raw).list().size)
        assertEquals("cap.Sesion.iniciar", CaptureRepo(st, id, NameResolver.Raw).list().single().name)
    }

    @Test fun hookBeforeItsDefIsNotLost() {
        val st = store("com.cap.nodef"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(hook(1, copy("tk"))))  // sin HOOK_DEF aún: queda como gancho común (el agente siempre manda la definición antes)
        assertEquals(1L, st.sessions().single().hookCount)
    }

    @Test fun summaryStoredAtWriteAndReindexUsesNewNames() {
        val st = store("com.cap.reidx"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def(), hook(1, copy("zzz", cls = "La/b;"))))  // sin mapping al grabar
        val real = NameResolver.of(deob("com.x.Token -> a.b:\n"))
        val repo = CaptureRepo(st, id, real)
        assertTrue(repo.search("com.x.token").isEmpty())
        assertEquals(1, repo.reindex())
        assertEquals(1, repo.search("com.x.token").size)
        assertTrue(repo.list().single().summary.contains("Token"))
    }

    @Test fun searchPagesAndCapsQuery() {
        val st = store("com.cap.page"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def()) + (1..5).map { hook(it.toLong(), copy("tk-$it")) })
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(5L, 4L), repo.search("tk-", limit = 2).map { it.id })
        assertEquals(listOf(3L, 2L), repo.search("tk-", limit = 2, beforeId = 4).map { it.id })
        assertTrue(repo.search("x".repeat(5000)).isEmpty())
    }

    @Test fun nameFilterIsInSqlWithSuffixAndEscapes() {
        val st = store("com.cap.names"); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, listOf(def(1, "cap.A.a"), def(2, "cap.A.a_1b2c3d"), def(3, "cap.A.ab"), def(4, "cap.A_a")) +
            (1..4).map { hook(it.toLong(), copy("tk-$it"), id = it) })
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(1L, 2L), repo.list(names = listOf("cap.A.a")).map { it.id })  // exacto o con sufijo _hash, no cap.A.ab ni cap.A_a
        assertEquals(listOf(2L, 1L), repo.search("tk-", names = listOf("cap.A.a")).map { it.id })
        // el filtro va en SQL: la página y el siguiente salen correctos
        assertEquals(listOf(2L), repo.search("tk-", limit = 1, names = listOf("cap.A.a")).map { it.id })
        assertEquals(listOf(1L), repo.search("tk-", limit = 1, beforeId = 2, names = listOf("cap.A.a")).map { it.id })
    }

    @Test fun callIdFilterRunsBeforeTheLimitAndKeepsCopyFlagsApart() {
        val st = store("com.cap.callid"); val id = st.openSession("1", 1, 1)
        fun h(ts: Long, call: Long) = AgentMessage.Hook(ts, 1, 1, 1, call, hook(ts, copy("x$ts")).values)
        // 250 filas ajenas (call 0) y 3 de la llamada 7: con el filtro después del límite no aparecerían
        st.appendBatch(id, listOf(def()) + (1L..250L).map { h(it, 0) } + (251L..253L).map { h(it, 7) })
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(251L, 252L, 253L), repo.listByCall(7, 0, 200).map { it.id })
        assertEquals(emptyList<Long>(), repo.listByCall(8, 0, 200).map { it.id })
        assertEquals(listOf(253L), repo.listByCall(7, 252, 200).map { it.id })
        assertEquals(0, repo.list(limit = 1).single().flags and 0xFF)  // los bits de copia no se mezclan con el id de llamada
    }

    @Test fun callIdKeepsTheFull32BitRequestIdWithoutAliasingUntagged() {
        val st = store("com.cap.callid32"); val id = st.openSession("1", 1, 1)
        fun h(ts: Long, call: Long) = AgentMessage.Hook(ts, 1, 1, 1, call, hook(ts, copy("x$ts")).values)
        // 0x800000 (antes se enmascaraba a 0 = sin etiquetar) y un id con el bit 31 puesto
        st.appendBatch(id, listOf(def(), h(1, 0), h(2, 0x800000L), h(3, 0xFFFFFFFEL), h(4, 0)))
        val repo = CaptureRepo(st, id, NameResolver.Raw)
        assertEquals(listOf(2L), repo.listByCall(0x800000, 0, 200).map { it.id })
        assertEquals(listOf(3L), repo.listByCall(0xFFFFFFFE.toInt(), 0, 200).map { it.id })
        assertEquals(emptyList<Long>(), repo.listByCall(0, 0, 200).map { it.id }.filter { it in 2L..3L })
    }
}
