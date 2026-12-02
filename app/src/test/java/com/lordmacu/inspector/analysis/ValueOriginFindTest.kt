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
}
