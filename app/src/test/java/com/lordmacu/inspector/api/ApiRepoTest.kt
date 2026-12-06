package com.lordmacu.inspector.api

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.deob
import com.lordmacu.inspector.memory.AllocRun
import com.lordmacu.inspector.memory.HeapHisto
import com.lordmacu.inspector.memory.MemoryPersistence
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.memory.TextSearch
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.MethodInfo
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ApiRepoTest {
    private class NoStore : MemoryPersistence {
        override fun saveHisto(sessionId: Long, h: HeapHisto) = 1L
        override fun saveObject(sessionId: Long, o: AgentMessage.HeapObject) = 1L
        override fun saveTextSearch(sessionId: Long, s: TextSearch) = 1L
        override fun saveAllocRun(sessionId: Long, r: AllocRun) = 1L
    }

    private class Fx(val repo: ApiRepo, val rpc: AgentRpc, val sent: ArrayList<ByteArray>) {
        fun req(i: Int) = ByteBuffer.wrap(sent[i], 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
        fun type(i: Int) = sent[i][4].toInt() and 0xFF
        fun handleAt9(i: Int) = ByteBuffer.wrap(sent[i], 9, 8).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private val d = deob()

    private fun TestScope.fx(allow: Boolean = true, caps: Int = 0xFF, d: Deobfuscator = this@ApiRepoTest.d): Fx {
        val sent = ArrayList<ByteArray>()
        val rpc = AgentRpc({ sent += it }, this, io = EmptyCoroutineContext)
        rpc.onMessage(AgentMessage.AgentCaps(caps))
        val names = NameResolver.of(d)
        val mem = MemoryRepo(rpc, NoStore(), 1, names, d, { 1000 }, EmptyCoroutineContext)
        return Fx(ApiRepo(rpc, names, d, mem, { allow }, { rpc.caps }), rpc, sent)
    }

    private fun obj(req: Int, h: Long, sig: String = "La/a;", fields: List<HeapField> = emptyList(), statics: Boolean = false, size: Long = 24) =
        AgentMessage.HeapObject(req, h, sig, 3, size, null, 0, fields, statics)

    private fun st(req: Int, s: Int = 0, n: Long = 1) = AgentMessage.ReplyStatus(req, s, n, 7, "")

    private fun method(sig: String, name: String = "s", mod: Int = 9, cls: String = "Lcom/fx/Calc;") = MethodInfo(cls, name, sig, mod)

    private fun TestScope.answerMethods(f: Fx, i: Int, vararg ms: MethodInfo) {
        runCurrent()
        assertEquals(0x98, f.type(i))
        f.rpc.onMessage(AgentMessage.Methods(f.req(i), 0, ms.toList()))
        runCurrent()
    }

    private fun result(req: Int, status: Int, v: WireValue = WireValue.Void, handle: Long = 0, ec: String = "", em: String = "") =
        AgentMessage.CallResult(req, status, 2_500_000, handle, v, ec, em)

    // ---------------------------------------------------------------- permisos

    @Test fun callRefusedWhenNotAllowed() = runTest {
        val f = fx(allow = false)
        try { f.repo.call("com.fx.Calc.s", listOf(JsonValue.JInt(1)), null); fail() } catch (e: ApiException) {
            assertEquals("Llamar métodos está apagado para esta app: actívalo en Apps", e.message)
        }
        assertTrue("no se debe mandar ni un byte", f.sent.isEmpty())
    }

    @Test fun noCapRequiresRelaunch() = runTest {
        val f = fx(caps = 0x81)  // HEAP + HEAP_TEXT, sin CALL: la app se lanzó sin allow call
        try { f.repo.call("com.fx.Calc.s", emptyList(), null); fail() } catch (e: ApiException) {
            assertTrue(e.message, e.message!!.startsWith("Relanza la app"))
        }
        assertTrue(f.sent.isEmpty())
    }

    @Test fun observeWithoutTagCapabilityRequiresRelaunch() = runTest {
        val f = fx(caps = AgentMessage.AgentCaps.CALL)  // CALL pero sin CALL_OBSERVE: agente que no etiqueta las capturas por reqId
        try { f.repo.call("com.fx.Calc.s", emptyList(), null, observe = true); fail() } catch (e: ApiException) {
            assertTrue(e.message, e.message!!.contains("reinicia la app con el Inspector actual"))
        }
        assertTrue(f.sent.isEmpty())
    }

    // --------------------------------------------------------------------- get

    @Test fun getStaticTranslatesWithMapping() = runTest {
        val f = fx()
        val r = async { f.repo.get("com.example.app.util.Helper.name") }
        runCurrent()
        assertEquals(1, f.sent.size)
        // HEAP_FIND_CLASSES con la clase OFUSCADA (a.a), no la real
        val n = ByteBuffer.wrap(f.sent[0], 9, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals("La/a;", String(f.sent[0], 13, n))
        f.rpc.onMessage(obj(f.req(0), 5, statics = true, size = 4, fields = listOf(HeapField("a", "Ljava/lang/String;", WireValue.Str("hola", false)))))
        f.rpc.onMessage(st(f.req(0)))
        val out = r.await()
        assertEquals("java.lang.String", out.type)
        assertEquals(WireValue.Str("hola", false), out.value)
        assertEquals(0L, out.handle)
    }

    @Test fun getPathWalksOpenPerHop() = runTest {
        val f = fx()
        val r = async { f.repo.get("#12.destino.valor") }
        runCurrent()
        assertEquals(12L, f.handleAt9(0))
        f.rpc.onMessage(obj(f.req(0), 12, fields = listOf(HeapField("destino", "La/a;", WireValue.Obj("La/a;", 9)))))
        f.rpc.onMessage(st(f.req(0)))
        runCurrent()
        assertEquals(2, f.sent.size)          // un OBJ_OPEN por salto
        assertEquals(12L, f.handleAt9(1))
        f.rpc.onMessage(obj(f.req(1), 13, fields = listOf(HeapField("valor", "I", WireValue.IntV(7)))))
        f.rpc.onMessage(st(f.req(1)))
        val out = r.await()
        assertEquals(WireValue.IntV(7), out.value)
        assertEquals("I", out.type)
        assertEquals(2, f.sent.size)
    }

    @Test fun getUnknownFieldSpanishError() = runTest {
        val f = fx()
        val r = async { runCatching { f.repo.get("#12.nada") } }
        runCurrent()
        f.rpc.onMessage(obj(f.req(0), 12, fields = listOf(HeapField("otro", "I", WireValue.IntV(1)))))
        f.rpc.onMessage(st(f.req(0)))
        val e = r.await().exceptionOrNull() as ApiException
        assertTrue(e.message, e.message!!.startsWith("No existe el campo nada"))
    }

    @Test fun getNineHopsRejected() = runTest {
        val f = fx()
        try { f.repo.get("#1.a.b.c.d.e.f.g.h.i"); fail() } catch (e: ApiException) {
            assertTrue(e.message, e.message!!.contains("demasiados saltos"))
        }
        assertTrue(f.sent.isEmpty())
    }

    // -------------------------------------------------------------------- call

    @Test fun callOnHashResolvesHandleViaHeapFind() = runTest {
        val f = fx()
        val r = async { f.repo.call("com.example.app.util.Helper.calc", listOf(JsonValue.JInt(3)), "com.example.app.util.Helper@1a2b") }
        answerMethods(f, 0, method("(I)I", "a", 1, "La/a;"))
        assertEquals(2, f.sent.size)          // HEAP_FIND por el hash
        val n = ByteBuffer.wrap(f.sent[1], 9, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals("La/a;", String(f.sent[1], 13, n))
        f.rpc.onMessage(obj(f.req(1), 77))
        f.rpc.onMessage(st(f.req(1)))
        runCurrent()
        assertEquals(3, f.sent.size)
        assertEquals(0x97, f.type(2))
        // CALL: flags(1) + 3 cadenas + handle(8)
        var off = 10
        repeat(3) { off += 4 + ByteBuffer.wrap(f.sent[2], off, 4).order(ByteOrder.LITTLE_ENDIAN).int }
        assertEquals(77L, ByteBuffer.wrap(f.sent[2], off, 8).order(ByteOrder.LITTLE_ENDIAN).long)
        assertEquals(0, f.sent[2][9].toInt() and 2)  // no estático
        f.rpc.onMessage(result(f.req(2), 0, WireValue.IntV(9)))
        val out = r.await()
        assertEquals("ok", out.status)
        assertEquals(WireValue.IntV(9), out.value)
    }

    @Test fun exceptionMappedToJson() = runTest {
        val f = fx()
        val r = async { f.repo.call("com.fx.Calc.s", emptyList(), null) }
        answerMethods(f, 0, method("()V"))
        f.rpc.onMessage(result(f.req(1), 11, ec = "Ljava/lang/IllegalStateException;", em = "fx-call-boom"))
        val out = r.await()
        assertEquals("exception", out.status)
        assertEquals("java.lang.IllegalStateException", out.excClass)
        val json = ApiJson.call(out) { it }
        assertTrue(json, json.contains("\"exception\":{\"class\":\"java.lang.IllegalStateException\",\"message\":\"fx-call-boom\"}"))
    }

    @Test fun timeoutMapped() = runTest {
        val f = fx()
        val r = async { f.repo.call("com.fx.Calc.s", emptyList(), null, timeoutMs = 1000) }
        answerMethods(f, 0, method("()V"))
        f.rpc.onMessage(result(f.req(1), 12))
        val out = r.await()
        assertEquals("timeout", out.status)
        assertTrue(out.note!!.contains("1000"))
    }

    @Test fun agentStatusesMapToSpanish() = runTest {
        for ((status, text) in listOf(9 to "actívalo en Apps", 8 to "no es del tipo", 10 to "--sig", 6 to "incoherentes")) {
            val f = fx()
            val r = async { runCatching { f.repo.call("com.fx.Calc.s", emptyList(), null) } }
            answerMethods(f, 0, method("()V"))
            f.rpc.onMessage(result(f.req(1), status))
            val e = r.await().exceptionOrNull() as ApiException
            assertTrue("${e.message}", e.message!!.contains(text))
        }
    }

    @Test fun callResolvesFromDeclaredNotTruncatedInherited() = runTest {
        // Regresión: la lista heredada se trunca (WebView >500) y pierde un método PROPIO; call debe resolver con la declarada.
        val f = fx()
        val r = async { f.repo.call("com.fx.Calc.s", emptyList(), null) }
        answerMethods(f, 0, method("()V"))        // primera consulta = declarada (inherited=false): trae el método
        f.rpc.onMessage(result(f.req(1), 0, WireValue.IntV(5)))  // si no lo hubiera resuelto, no llegaría a este req
        val out = r.await()
        assertEquals("ok", out.status)
        assertEquals(WireValue.IntV(5), out.value)
    }

    @Test fun callFallsBackToInheritedWhenNotDeclared() = runTest {
        val f = fx()
        val r = async { f.repo.call("com.fx.Calc.s", emptyList(), null) }
        answerMethods(f, 0)                        // declarada vacía
        answerMethods(f, 1, method("()V"))         // cae a la heredada, que sí lo trae
        f.rpc.onMessage(result(f.req(2), 0, WireValue.IntV(7)))
        val out = r.await()
        assertEquals("ok", out.status)
        assertEquals(WireValue.IntV(7), out.value)
    }

    @Test fun callPrefersRealNameOverMethodObfuscatedToSameName() = runTest {
        // sumar -> b y b -> c: llamar al real `b` no debe invocar a `sumar` (ofuscado a `b`).
        val f = fx(d = deob("com.fx.Calc -> a.a:\n    int sumar(int) -> b\n    int b(int) -> c\n"))
        val r = async { f.repo.call("com.fx.Calc.b", listOf(JsonValue.JInt(1)), null) }
        answerMethods(f, 0, method("(I)I", "b", 9, "La/a;"), method("(I)I", "c", 9, "La/a;"))
        var off = 10
        off += 4 + ByteBuffer.wrap(f.sent[1], off, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val n = ByteBuffer.wrap(f.sent[1], off, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals("c", String(f.sent[1], off + 4, n))
        f.rpc.onMessage(result(f.req(1), 0, WireValue.IntV(1)))
        assertEquals("ok", r.await().status)
    }

    @Test fun methodsListHasRealNames() = runTest {
        val f = fx()
        val r = async { f.repo.methods("com.example.app.util.Helper", true) }
        answerMethods(f, 0, MethodInfo("La/a;", "a", "(I)I", 1), MethodInfo("La/a;", "zz", "()V", 9))
        val list = r.await()
        assertEquals("calc", list[0].realName)
        assertEquals(false, list[0].isStatic)
        assertEquals("zz", list[1].realName)
        assertEquals(true, list[1].isStatic)
    }
}
