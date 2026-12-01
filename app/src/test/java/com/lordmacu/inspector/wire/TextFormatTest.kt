package com.lordmacu.inspector.wire

import com.lordmacu.inspector.wire.AgentMessage.*
import org.junit.Assert.*
import org.junit.Test

class TextFormatTest {
    private val defs = mapOf(4L to MethodDef(4, "Lcom/x/Steps;", "parse", "(Ljava/lang/String;)V"))

    @Test fun enter() {
        val m = Enter(1, 2, 1, 4, listOf(WireValue.Str("hola", false)))
        assertEquals("  -> com.x.Steps.parse(\"hola\")", TextFormat.line(m, defs))
    }

    @Test fun exitVoidAndValue() {
        assertEquals("<- com.x.Steps.parse", TextFormat.line(Exit(1, 2, 0, 4, false, WireValue.Void), defs))
        assertEquals(
            "  <- com.x.Steps.parse = 5 !exception",
            TextFormat.line(Exit(1, 2, 1, 4, true, WireValue.IntV(5)), defs),
        )
    }

    @Test fun values() {
        assertEquals("\"ab\"…", TextFormat.value(WireValue.Str("ab", true)))
        assertEquals("Y@ff", TextFormat.value(WireValue.Obj("Lcom/x/Y;", 255)))
        assertEquals("null", TextFormat.value(WireValue.Null))
    }

    @Test fun nonTraceMessagesHaveNoLine() {
        assertNull(TextFormat.line(Dropped(1), defs))
    }
}
