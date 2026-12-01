package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.store.EventRow
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventDetailTest {
    private val defs = mapOf(4L to AgentMessage.MethodDef(4, "Lcom/x/Pipeline;", "run", "(Ljava/lang/String;I)Ljava/lang/String;"))
    private val threads = mapOf(7 to "main")

    @Test fun enterShowsEveryArgumentInFull() {
        val long = "a".repeat(3000)
        val row = EventRow(12, AgentMessage.Enter(99, 7, 2, 4, listOf(WireValue.Str(long, true), WireValue.Boxed("Ljava/lang/Integer;", WireValue.IntV(5)))))
        val d = eventDetail(row, defs, threads)
        assertEquals("#12 · hilo main (7) · profundidad 2 · t=99 ns", d[0])
        assertEquals("→ com.x.Pipeline.run(Ljava/lang/String;I)Ljava/lang/String;", d[1])
        assertTrue(d[2].startsWith("arg0 = \"$long\""))  // sin cortar en la UI
        assertTrue(d[2].endsWith("(cortado por el agente)"))
        assertEquals("arg1 = Integer(5)", d[3])
    }

    @Test fun exitShowsReturnOrException() {
        val ok = eventDetail(EventRow(1, AgentMessage.Exit(1, 8, 0, 4, false, WireValue.Obj("Lcom/x/Token;", 0xab))), defs, threads)
        assertEquals("#1 · hilo ? (8) · profundidad 0 · t=1 ns", ok[0])
        assertEquals("retorno = com.x.Token@ab", ok[2])
        val threw = eventDetail(EventRow(2, AgentMessage.Exit(1, 7, 0, 9, true, WireValue.Void)), defs, threads)
        assertEquals("← 0x9", threw[1])
        assertEquals("terminó lanzando una excepción", threw[2])
        assertEquals("retorno: (void)", eventDetail(EventRow(3, AgentMessage.Exit(1, 7, 0, 4, false, WireValue.Void)), defs, threads)[2])
    }
}
