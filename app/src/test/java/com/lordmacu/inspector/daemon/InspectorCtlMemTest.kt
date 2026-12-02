package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.WireValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectorCtlMemTest {
    /** Agente falso: contesta cada comando con [answer] (reqId, tipo, trama). */
    private class FakeAgent(val answer: (Int, Int, ByteArray) -> List<AgentMessage>) : AgentSource {
        val q = LinkedBlockingQueue<AgentMessage>(listOf(AgentMessage.Hello(3, 1, "p", false)))
        val sent = ArrayList<ByteArray>()
        @Volatile var open = true
        override fun send(frame: ByteArray) {
            sent += frame
            val b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
            answer(b.getInt(5), frame[4].toInt() and 0xFF, frame).forEach(q::put)
        }
        override fun messages() = generateSequence { if (open) q.take() else null }
        override fun close() { open = false; q.put(AgentMessage.AgentCaps(0)) }
    }

    private val entrada = "Lcom/lordmacu/fixture/mem/Entrada;"

    @Test fun stepsResolveHandlesAndFieldNames() {
        val agent = FakeAgent { req, type, _ ->
            when (type) {
                0x87 -> listOf(
                    AgentMessage.HeapObject(req, 5, entrada, 0x1a, 16, null, 0,
                        listOf(HeapField("clave", "Ljava/lang/String;", WireValue.Str("k1", false)), HeapField("valor", "I", WireValue.IntV(1)))),
                    AgentMessage.ReplyStatus(req, 0, 1, 2_000_000, "ok"),
                )
                0x88 -> listOf(AgentMessage.ReplyStatus(req, 3, 0, 0, "no existe"))
                0x89 -> listOf(AgentMessage.HeapRefs(req, 0, listOf(HeapRef(0, 9, "[Ljava/lang/Object;", 0x2b, "[1]"))), AgentMessage.ReplyStatus(req, 0, 1, 700_000_000, "ok"))
                else -> listOf(AgentMessage.ReplyStatus(req, 2, 0, 0, ""))
            }
        }
        val out = mutableListOf<String>()
        val ok = InspectorCtl.runMem(agent, listOf("find $entrada max=3", "open @1 field=valor from=2", "refs @1", "sleep 1"), { out += it })
        assertTrue(out.toString(), ok)
        assertTrue(out.toString(), out.contains("[mem] obj #5 $entrada clave=\"k1\" valor=1"))
        assertTrue(out.toString(), out.any { it.startsWith("[mem] status 3 no existe") })
        assertTrue(out.toString(), out.contains("[mem]   ref tipo=0 #9 [Ljava/lang/Object;@2b vía=[1]"))
        assertTrue(out.toString(), out.any { it.startsWith("[mem] status 0 ok count=1 pausa=700.0 ms req=3") })
        val open = ByteBuffer.wrap(agent.sent[1]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x88, agent.sent[1][4].toInt() and 0xFF)
        assertEquals(2, open.getInt(5))       // reqId = número de paso
        assertEquals(5L, open.getLong(9))     // @1 = primer handle del paso 1
        assertEquals(1, open.getInt(17))      // field=valor -> índice 1
        assertEquals(2, open.getInt(21))      // from=2
    }

    @Test fun staticsViewPrintsUninitialized() {
        val sig = "Lcom/lordmacu/fixture/mem/ConfigTardia;"
        val lines = InspectorCtl.memLines(AgentMessage.HeapObject(1, 1L shl 62, sig, 0, 3, null, 0,
            listOf(HeapField("VALOR", "Ljava/lang/String;", WireValue.Unreadable)), statics = true))
        assertEquals(listOf("[mem] estáticos $sig sin inicializar"), lines)
        val init = InspectorCtl.memLines(AgentMessage.HeapObject(1, 1L shl 62, "La;", 0, 7, null, 0,
            listOf(HeapField("MODO", "Ljava/lang/String;", WireValue.Str("prueba", false)), HeapField("NIVEL", "I", WireValue.IntV(7))), statics = true))
        assertEquals(listOf("[mem] estáticos La; MODO=\"prueba\" NIVEL=7"), init)
    }

    @Test fun badStepOrMissingHandleFailsWithoutSending() {
        val agent = FakeAgent { req, _, _ -> listOf(AgentMessage.ReplyStatus(req, 0, 0, 0, "ok")) }
        val out = mutableListOf<String>()
        assertFalse(InspectorCtl.runMem(agent, listOf("open @1", "volar"), { out += it }))
        assertTrue(agent.sent.isEmpty())
        assertTrue(out.toString(), out.any { it.contains("no devolvió ningún handle") })
        assertTrue(out.toString(), out.any { it.contains("paso desconocido: volar") })
    }

    @Test fun textStepBuildsHeapFindTextFrames() {
        fun frame(line: String) = (InspectorCtl.parseMemStep(3, line) as InspectorCtl.MemStep.Send).frame(emptyMap(), emptyMap())
        val tail = { f: ByteArray -> f.copyOfRange(f.size - 2, f.size).toList() }
        // "a b=c" con espacio y '='; ci -> modo 1; in=s -> dónde 1; max=5
        val f = frame("text \"a b=c\" ci in=s max=5")
        assertEquals(com.lordmacu.inspector.wire.Commands.heapFindText(3, "a b=c".toByteArray(), 1, 1, 5).toList(), f.toList())
        // hex -> modo 2 (crudo), bytes decodificados
        assertEquals(com.lordmacu.inspector.wire.Commands.heapFindText(3, byteArrayOf(0x63, 0x6f, 0x72), 4, 2, 100).toList(),
            frame("text 636f72 hex in=b").toList())
        assertEquals(listOf<Byte>(0x78, 0x79), tail(frame("text xy")))
        assertTrue(runCatching { frame("text \"x\" in=z") }.isFailure)
        assertTrue(runCatching { frame("text zz hex") }.isFailure)
    }
}
