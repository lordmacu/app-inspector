package com.lordmacu.inspector.analysis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.store.CaptureStoreTest
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AgentMessage.Enter
import com.lordmacu.inspector.wire.AgentMessage.Exit
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** `ValueOrigin.find` de punta a punta: sesiones sintéticas indexadas por el indexador de la propia sesión. */
@RunWith(RobolectricTestRunner::class)
class ValueOriginFindTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var n = 0
    private fun store() = SessionStore(ctx, "com.test.vo${n++}").also { it.indexObjects = false }
    private fun s(v: String) = WireValue.Str(v, false)
    private val defs = listOf(
        AgentMessage.MethodDef(1, "LOrigen;", "token", "()Ljava/lang/String;"), AgentMessage.MethodDef(2, "LCadena;", "a", "(Ljava/lang/String;)V"),
        AgentMessage.MethodDef(3, "LCadena;", "b", "(Ljava/lang/String;)V"),
    )

    @Test fun findsOriginAndPathThroughFts() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + listOf(
            Exit(10, 1, 0, 1, false, s("fx-origen-7731")), Exit(11, 1, 0, 1, false, s("origen 7731")),
            Enter(12, 1, 0, 2, listOf(s("fx-origen-7731"))), Enter(13, 1, 0, 3, listOf(s("fx-origen-7731"))),
        ))
        val r = ValueOrigin.find(st, id, "fx-origen-7731", NameResolver.Raw)
        assertEquals("← retorno de Origen.token", r.origin!!.label); assertFalse(r.outsideTrace)
        assertEquals(listOf("→ arg0 de Cadena.a", "→ arg0 de Cadena.b"), r.path.map { it.label })
        assertEquals(3, r.total)
    }

    @Test fun ciAndPagingAndNoMatch() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + (1..30).map { Enter(it.toLong(), 1, 0, 2 + it % 2L, listOf(s("Valor-XYZ"))) })
        assertEquals(0, ValueOrigin.find(st, id, "valor-xyz", NameResolver.Raw).total)
        val r = ValueOrigin.find(st, id, "valor-xyz", NameResolver.Raw, caseSensitive = false, limit = 5)
        assertEquals(30, r.total); assertEquals(5, r.path.size); assertTrue(r.truncated); assertTrue(r.outsideTrace); assertNull(r.origin)
        assertNull(ValueOrigin.find(st, id, "nada-aqui", NameResolver.Raw).first)
    }

    @Test fun captureMergedAsSrc3() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + listOf(
            CaptureStoreTest.def(), CaptureStoreTest.hook(5, CaptureStoreTest.copy("tk-7f3a")),
            Enter(9, 1, 0, 2, listOf(s("tk-7f3a"))),
        ))
        val r = ValueOrigin.find(st, id, "tk-7f3a", NameResolver.Raw)
        assertEquals(3, r.origin!!.src); assertEquals(255, r.origin!!.role)   // ret.valor cuenta como origen
        assertEquals(listOf(0), r.path.map { it.src })
        assertEquals(1, ValueOrigin.find(st, id, "TK-7F3A", NameResolver.Raw, caseSensitive = false).path.size)
    }

    @Test fun candidateCapMarksTruncated() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + (1..ValueOrigin.MAX_CANDIDATES + 50).map { Enter(it.toLong(), 1, 0, 2, listOf(s("capx-$it"))) })
        val r = ValueOrigin.find(st, id, "capx", NameResolver.Raw, limit = 10_000)
        assertTrue(r.truncated); assertTrue(r.total <= ValueOrigin.MAX_CANDIDATES)
    }

    @Test fun oldestCaptureNotDroppedBeyond200() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + listOf(CaptureStoreTest.def()) + (1..250).map { CaptureStoreTest.hook(it.toLong(), CaptureStoreTest.copy("tk-7f3a")) })
        val r = ValueOrigin.find(st, id, "tk-7f3a", NameResolver.Raw, limit = 1000)
        assertEquals(1L, r.origin!!.seq); assertEquals(250, r.total)
    }

    @Test fun oneHookCompletingTwoExchangesOnlyReportsTheOneWithTheValue() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        fun b(x: String) = x.toByteArray().let { WireValue.Bytes(it, false, it.size.toLong()) }
        fun resp(body: String) = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body"
        st.appendBatch(id, listOf(
            AgentMessage.HookDef(1, "net", "tls.write"), AgentMessage.HookDef(2, "net", "tls.read"),
            AgentMessage.Hook(10, 1, 1, 0, 5, listOf(b("GET /a HTTP/1.1\r\nHost: h.test\r\n\r\nGET /b HTTP/1.1\r\nHost: h.test\r\n\r\n"))),
            // una sola lectura cierra las dos respuestas (mismo seq de gancho); el valor solo está en la de /b
            AgentMessage.Hook(20, 1, 2, 1, 5, listOf(b(resp("{\"t\":\"nada\"}") + resp("{\"t\":\"tokenzz9\"}")))),
        ))
        st.closeSession(id, 100, 0)
        ValueOrigin.find(st, id, "tokenzz9", NameResolver.Raw)  // indexa
        val db = st.writableDatabase
        db.execSQL("UPDATE net_x SET last_seq=4")  // ambos intercambios con el mismo seq de gancho
        assertEquals(2, db.rawQuery("SELECT COUNT(*) FROM net_x", null).use { it.moveToFirst(); it.getLong(0) })
        val r = ValueOrigin.find(st, id, "tokenzz9", NameResolver.Raw)
        assertEquals("respuesta de GET /b", r.origin!!.label); assertEquals(1, r.total)
    }

    @Test fun oldFormatIndexIsRebuiltInsteadOfMixed() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        fun b(x: String) = x.toByteArray().let { WireValue.Bytes(it, false, it.size.toLong()) }
        fun req(path: String) = "GET $path HTTP/1.1\r\nHost: h.test\r\n\r\n"
        fun resp(body: String) = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body"
        st.appendBatch(id, listOf(
            AgentMessage.HookDef(1, "net", "tls.write"), AgentMessage.HookDef(2, "net", "tls.read"),
            AgentMessage.Hook(10, 1, 1, 0, 5, listOf(b(req("/a")))),
            AgentMessage.Hook(20, 1, 2, 1, 5, listOf(b(resp("{\"t\":\"nada\"}")))),
            AgentMessage.Hook(30, 1, 1, 0, 6, listOf(b(req("/b")))),
            AgentMessage.Hook(40, 1, 2, 1, 6, listOf(b(resp("{\"t\":\"tokenzz9\"}")))),
        ))
        st.closeSession(id, 100, 0)
        assertEquals(2, ValueOrigin.find(st, id, "tokenzz9", NameResolver.Raw).origin!!.src)
        // simula un índice de formato viejo: sin versión y con un docid de red por seq de gancho (apuntaría a net_x.id=1 = /a)
        val db = st.writableDatabase
        db.execSQL("UPDATE sessions SET ana_fmt=0")
        db.execSQL("INSERT INTO val_fts_$id(docid, v) VALUES(?, 'legacyzz1')", arrayOf<Any>(ValueExtractor.docid(1, 2, ValueExtractor.ROLE_RESP)))
        assertEquals(0, ValueOrigin.find(st, id, "legacyzz1", NameResolver.Raw).total)
        assertEquals("respuesta de GET /b", ValueOrigin.find(st, id, "tokenzz9", NameResolver.Raw).origin!!.label)
    }

    @Test fun netPrefixOnlyIsNeverOrigin() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        fun b(x: String) = x.toByteArray().let { WireValue.Bytes(it, false, it.size.toLong()) }
        val body = "{\"t\":\"token123\"}"
        st.appendBatch(id, listOf(
            AgentMessage.HookDef(1, "net", "tls.write"), AgentMessage.HookDef(2, "net", "tls.read"),
            AgentMessage.Hook(10, 1, 1, 0, 5, listOf(b("GET /items HTTP/1.1\r\nHost: h.test\r\n\r\n"))),
            AgentMessage.Hook(20, 1, 2, 1, 5, listOf(b("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body"))),
        ))
        st.closeSession(id, 100, 0)
        val prefix = ValueOrigin.find(st, id, "tok", NameResolver.Raw)
        assertNull(prefix.origin); assertNull(prefix.first)
        assertTrue(prefix.path.single().approx)
        assertEquals(2, ValueOrigin.find(st, id, "token123", NameResolver.Raw).origin!!.src)
    }

    @Test fun cryptoArgMarksValueSeenAsCipherInput() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + listOf(
            CaptureStoreTest.def(1, "cap.Cipher.doFinal.habc"),
            CaptureStoreTest.hook(5, CaptureStoreTest.copy("fk-9a2c", step = "arg0")),
        ))
        assertTrue(ValueOrigin.find(st, id, "fk-9a2c", NameResolver.Raw).cryptoArg)
    }

    @Test fun cryptoArgFromCryptoEventInputNotOutput() = runBlocking {
        // evento `crypto` (no captura): Cipher.doFinal emite {entrada, salida} en el RETORNO
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + listOf(
            AgentMessage.HookDef(7, "crypto", "crypto.final"),
            AgentMessage.Hook(10, 1, 7, 1, 0, listOf(s("in-claro-4411"), s("out-salida-9922"))),
        ))
        val inp = ValueOrigin.find(st, id, "in-claro-4411", NameResolver.Raw)
        assertTrue("la entrada de la op crypto es cryptoArg", inp.cryptoArg)
        val out = ValueOrigin.find(st, id, "out-salida-9922", NameResolver.Raw)
        assertFalse("la salida no es cryptoArg", out.cryptoArg)
        assertEquals("la salida ahora sí se indexa (antes se descartaba)", 1, out.total)
    }

    @Test fun cryptoArgFalseForOutputOrNonCrypto() = runBlocking {
        val st = store(); val id = st.openSession("1", 1, 1)
        st.appendBatch(id, defs + listOf(
            CaptureStoreTest.def(1, "cap.Cipher.doFinal.habc"),
            CaptureStoreTest.hook(5, CaptureStoreTest.copy("out-7f3a", step = "ret")),        // salida de crypto, no entrada
            CaptureStoreTest.def(2, "cap.Repo.load"),
            CaptureStoreTest.hook(6, CaptureStoreTest.copy("plain-42", step = "arg0"), id = 2), // arg, pero clase no-crypto
        ))
        assertFalse(ValueOrigin.find(st, id, "out-7f3a", NameResolver.Raw).cryptoArg)
        assertFalse(ValueOrigin.find(st, id, "plain-42", NameResolver.Raw).cryptoArg)
    }
}
