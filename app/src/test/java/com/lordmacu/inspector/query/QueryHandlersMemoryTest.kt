package com.lordmacu.inspector.query

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.memory.AllocRun
import com.lordmacu.inspector.memory.HeapHisto
import com.lordmacu.inspector.memory.MemoryPersistence
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.memory.TextSearch
import com.lordmacu.inspector.service.AgentRpc
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** `memory()` con un agente falso que contesta de inmediato según [mode]. */
@RunWith(RobolectricTestRunner::class)
class QueryHandlersMemoryTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var mode = "ok"
    private val sent = ArrayList<ByteArray>()

    private object NoStore : MemoryPersistence {
        override fun saveHisto(sessionId: Long, h: HeapHisto) = 0L
        override fun saveObject(sessionId: Long, o: AgentMessage.HeapObject) = 0L
        override fun saveTextSearch(sessionId: Long, s: TextSearch) = 0L
        override fun saveAllocRun(sessionId: Long, r: AllocRun) = 0L
    }

    private val handlers = object : QueryHandlers(ctx, snapshotter = { null }) {
        override fun memoryRepo(pkg: String): Pair<MemoryRepo, Long> {
            lateinit var rpc: AgentRpc
            rpc = AgentRpc({ f ->
                sent += f
                val req = ByteBuffer.wrap(f, 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val type = f[4].toInt() and 0xFF
                when {
                    mode == "gone" -> rpc.onMessage(AgentMessage.ReplyStatus(req, 3, 0, 0, ""))
                    mode == "bad" -> rpc.onMessage(AgentMessage.ReplyStatus(req, 6, 0, 0, ""))
                    type == 0xA2 -> rpc.onMessage(AgentMessage.ReplyStatus(req, 0, 1, 0, ""))  // CMD_PIN
                    type == 0xA3 -> rpc.onMessage(AgentMessage.HandleBytes(req, 1, 10L, 0L, byteArrayOf(1, 2, 3, 4)))  // CMD_HANDLE_READ (0xA2 lo tomó PIN)
                    else -> {
                        val o = AgentMessage.HeapObject(req, 5, "Lcom/x/Token;", 0x1a2b, 16, null, 0, listOf(HeapField("text", "I", WireValue.IntV(1))))
                        rpc.onMessage(o)
                        rpc.onMessage(AgentMessage.ReplyStatus(req, 0, 1, 0, ""))
                    }
                }
            }, CoroutineScope(Dispatchers.Default))
            rpc.onMessage(AgentMessage.AgentCaps(0xFF))
            return MemoryRepo(rpc, NoStore, 7, NameResolver.Raw, null, { 0L }) to 7L
        }
    }

    @Test fun noLiveMsgDistinguishesRespawnFromNeverLaunched() {
        val h = object : QueryHandlers(ctx, snapshotter = { null }) {}
        fun sess(state: SessionState, pid: Int = 0, err: String? = null) = LiveSession("com.x", 0, 0, 0, false, state, error = err, pid = pid)
        assertTrue(h.noLiveMsg(null, "com.x").startsWith("sin sesión viva de com.x"))  // nunca lanzada
        // app que se reinició sola: la sesión terminó y lo dice, con el pid que murió
        h.noLiveMsg(sess(SessionState.FAILED, pid = 1234, err = "proceso perdido"), "com.x").let {
            assertTrue(it, it.contains("terminó") && it.contains("pid 1234") && it.contains("reiniciarse") && it.contains("proceso perdido"))
        }
        // enlace perdido pero la app sigue viva: reconectar
        h.noLiveMsg(sess(SessionState.DISCONNECTED, pid = 55), "com.x").let { assertTrue(it, it.contains("enlace") && it.contains("pid 55")) }
    }

    private fun err(f: () -> Unit): String = try { f(); fail("debía fallar"); "" } catch (e: QueryException) { e.message!! }
    private fun run(line: String) = handlers.memory(QueryProtocol.parse(line) as QueryRequest.MemoryQuery).toString(Charsets.UTF_8)

    @Test fun classAtHashAndHandleBothWork() {
        val byHash = run("object com.x com.x.Token@1a2b")
        assertTrue(byHash, byHash.contains("\"class\":\"com.x.Token\"") && byHash.contains("\"hashHex\":\"1a2b\"") && byHash.contains("\"sessionId\":7"))
        assertEquals(1, sent.size)  // por clase+hash: un solo HEAP_FIND
        val byHandle = run("object com.x 5 --field 0")
        assertTrue(byHandle, byHandle.contains("\"object\""))
        assertEquals(2, sent.size)
    }

    @Test fun staticsFieldOpensInitializedView() {
        val j = run("statics com.x com.x.Token")
        assertTrue(j, j.contains("\"classes\""))
        assertTrue(run("statics com.x com.x.Token --field 0").contains("\"object\""))
    }

    @Test fun goneMapsToClearMessage() {
        mode = "gone"
        assertTrue(err { run("object com.x 5") }.startsWith("El objeto ya no existe (GC)"))
        assertTrue(err { run("heap com.x com.x.Nada") }.contains("no está cargada"))
    }

    @Test fun pinAndUnpinSendTheModeAndMapErrors() {
        assertTrue(run("pin com.x 5").contains("\"pinned\":true"))
        assertEquals(0xA2, sent.last()[4].toInt() and 0xFF)
        assertEquals(1, sent.last()[9].toInt())
        assertTrue(run("unpin com.x all").contains("\"pinned\":false"))
        assertEquals(3, sent.last()[9].toInt())
        mode = "gone"
        assertTrue(err { run("pin com.x 5") }.startsWith("El objeto ya no existe (GC)"))
        mode = "bad"
        assertEquals("Pedido inválido", err { run("pin com.x 5") })
    }

    @Test fun invalidFieldGetsOwnMessageOnlyWithField() {
        mode = "bad"
        assertTrue(err { run("object com.x 5 --field 0") }.startsWith("No se puede abrir ese campo"))
        assertEquals("Pedido inválido", err { run("object com.x 5") })
    }

    @Test fun readHandleRindeChunkYTotal() {
        val r = run("read com.x 5 --offset 0 --len 4096")
        assertTrue(r, r.contains("\"total\":10") && r.contains("\"offset\":0") && r.contains("\"len\":4") &&
            r.contains("\"kind\":\"bytes\"") && r.contains("\"encoding\":\"hex\"") && r.contains("\"chunk\":\"01020304\"") &&
            r.contains("\"more\":true") && r.contains("\"handle\":5"))
        val b64 = run("read com.x 5 --enc base64")
        assertTrue(b64, b64.contains("\"encoding\":\"base64\"") && b64.contains("\"chunk\":\"AQIDBA==\""))
        val txt = run("read com.x 5 --enc text")
        assertTrue(txt, txt.contains("\"encoding\":\"text\""))
    }

    @Test fun readHandleGoneDaMensajeClaro() {
        mode = "gone"
        assertTrue(err { run("read com.x 5") }.contains("ya no existe"))
    }
}
