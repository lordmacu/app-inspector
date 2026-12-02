package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.InputValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectorCtlIvsTest {
    private class FakeAgent(val answer: (Int, Int) -> List<AgentMessage>) : AgentSource {
        val q = LinkedBlockingQueue<AgentMessage>(listOf(AgentMessage.Hello(3, 1, "p", false)))
        val sent = ArrayList<ByteArray>()
        @Volatile var open = true
        override fun send(frame: ByteArray) {
            sent += frame
            answer(ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).getInt(5), frame[4].toInt() and 0xFF).forEach(q::put)
        }
        override fun messages() = generateSequence { if (open) q.take() else null }
        override fun close() { open = false; q.put(AgentMessage.AgentCaps(0)) }
    }

    private val calc = "Lcom/lordmacu/fixture/iv/Calculo;"

    @Test fun valuesParse() {
        assertEquals(InputValue.I(99), InspectorCtl.parseIvsValue("99"))
        assertEquals(InputValue.J(9_999_999_999), InspectorCtl.parseIvsValue("9999999999"))
        assertEquals(InputValue.Z(true), InspectorCtl.parseIvsValue("true"))
        assertEquals(InputValue.Null, InspectorCtl.parseIvsValue("null"))
        assertEquals(InputValue.Str("hola mundo"), InspectorCtl.parseIvsValue("\"hola%20mundo\""))
        assertEquals(InputValue.Handle(5), InspectorCtl.parseIvsValue("#5"))
        assertEquals(InputValue.D(1.5), InspectorCtl.parseIvsValue("1.5"))
        for (bad in listOf("abc", "#x", "#0", "\"")) {
            try { InspectorCtl.parseIvsValue(bad); throw AssertionError(bad) } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun stepsNumberRulesAndPrintEvents() {
        val agent = FakeAgent { req, type ->
            val events = if (type == 0x91 && req == 1) listOf(AgentMessage.IvEvent(1, 2, 0, 1, 0, "$calc.doble(I)I → 99")) else emptyList()
            events + AgentMessage.ReplyStatus(req, 0, if (type == 0x91) 1 else 0, 0, "ok")
        }
        val out = ArrayList<String>()
        val ok = InspectorCtl.runIvs(agent, listOf(
            "rule-return $calc doble (I)I 99",
            "rule-arg Lcom/lordmacu/fixture/iv/Saludo; texto (Ljava/lang/String;)Ljava/lang/String; 0 \"mundo\" once",
            "rule-clear 1",
            "rule-return $calc doble (I)I 77 if=arg0==22",
            "sleep 1",
            "clear-all",
        ), { out += it }, 2_000, 2_000)
        assertTrue(out.joinToString("\n"), ok)
        assertEquals(5, agent.sent.size)
        assertArrayEquals(Commands.ivRuleSet(1, 1, calc, "doble", "(I)I", 0, 0, InputValue.I(99), "", 0), agent.sent[0])
        assertArrayEquals(Commands.ivRuleSet(2, 2, "Lcom/lordmacu/fixture/iv/Saludo;", "texto", "(Ljava/lang/String;)Ljava/lang/String;", 1, 0, InputValue.Str("mundo"), "", 1), agent.sent[1])
        assertArrayEquals(Commands.ivRuleClear(3, 1), agent.sent[2])
        assertArrayEquals(Commands.ivRuleSet(4, 3, calc, "doble", "(I)I", 0, 0, InputValue.I(77), "arg0==22", 0), agent.sent[3])
        assertArrayEquals(Commands.ivClearAll(6), agent.sent[4])
        assertTrue(out.contains("[iv] status 0 count 1 req=1 ok: ok"))
        assertTrue(out.contains("[iv] evento 0 regla 1 $calc.doble(I)I → 99"))
    }

    @Test fun netRuleStepsSendRuleAndRenderServedChunk() {
        val resp = "HTTP/1.1 200 OK\r\nContent-Length: 16\r\n\r\n{\"modo\":\"falso\"}".toByteArray(Charsets.ISO_8859_1)
        val file = java.io.File.createTempFile("config-falso", ".http").apply { writeBytes(resp); deleteOnExit() }
        val agent = FakeAgent { req, type ->
            // net-rule (0x93): instalada; luego el agente anuncia el gancho virtual y sirve un trozo por net.iv.read.
            if (type == 0x93 && req == 1) listOf(
                AgentMessage.HookDef(0x1234, "net", "net.iv.read"),
                AgentMessage.IvEvent(1, 2, 3, 1, 0x55, "https://127.0.0.1:4430/config <- regla 1 GET */config"),
                AgentMessage.Hook(1, 2, 0x1234, 1, 0x55, listOf(com.lordmacu.inspector.wire.WireValue.Bytes(resp, false, resp.size.toLong()))),
                AgentMessage.ReplyStatus(req, 0, 1, 0, "ok"),
            ) else listOf(AgentMessage.ReplyStatus(req, 0, if (type == 0x94) 1 else 0, 0, "ok"))
        }
        val out = ArrayList<String>()
        val ok = InspectorCtl.runIvs(agent, listOf(
            "net-rule GET */config ${file.absolutePath}",
            "net-rule-clear 1",
        ), { out += it }, 2_000, 2_000)
        assertTrue(out.joinToString("\n"), ok)
        assertArrayEquals(Commands.ivNetRuleSet(1, 1, "GET", "*/config", 0, resp), agent.sent[0])
        assertArrayEquals(Commands.ivNetRuleClear(2, 1), agent.sent[1])
        assertTrue(out.any { it.startsWith("[iv] evento 3 regla 1 ") })
        assertTrue(out.any { it.startsWith("[net] net.iv.read ") && it.contains("HTTP/1.1 200") && it.contains("{\"modo\":\"falso\"}") })
    }

    @Test fun netRuleAnyMethodAndMissingFile() {
        val resp = "HTTP/1.1 204 No Content\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val file = java.io.File.createTempFile("config-204", ".http").apply { writeBytes(resp); deleteOnExit() }
        val agent = FakeAgent { req, _ -> listOf(AgentMessage.ReplyStatus(req, 0, 1, 0, "ok")) }
        val out = ArrayList<String>()
        // metodo "*" = cualquiera (cadena vacia); archivo inexistente = paso invalido.
        val ok = InspectorCtl.runIvs(agent, listOf(
            "net-rule * */x ${file.absolutePath} once",
            "net-rule GET */y /no/existe.http",
        ), { out += it }, 2_000, 2_000)
        assertFalse(ok)
        assertArrayEquals(Commands.ivNetRuleSet(1, 1, "", "*/x", 1, resp), agent.sent[0])
        assertTrue(out.any { it.startsWith("[iv] paso 2 inválido") })
    }

    @Test fun refusedAndBadStepsFail() {
        val agent = FakeAgent { req, _ -> listOf(AgentMessage.ReplyStatus(req, 9, 0, 0, "no permitido")) }
        val out = ArrayList<String>()
        val ok = InspectorCtl.runIvs(agent, listOf("rule-return $calc doble (I)I 99", "volar"), { out += it }, 2_000, 2_000)
        assertFalse(ok)  // el paso inválido falla; el 9 se imprime
        assertTrue(out.any { it.startsWith("[iv] status 9 count 0 req=1 no permitido") })
        assertTrue(out.any { it.startsWith("[iv] paso 2 inválido") })
    }
}
