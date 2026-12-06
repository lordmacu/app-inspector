package com.lordmacu.inspector.memory

import com.lordmacu.inspector.ui.bubble.TextHit
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.AllocFrame
import com.lordmacu.inspector.wire.CopyField
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryJsonTest {
    /** M5: leer por trozos un String o char[] con acentos y emoji, como el cliente (offset + len), no parte caracteres. */
    @Test fun handleReadTextChunksNeverSplitACharacter() {
        val s = "aañ€😀b".repeat(3)
        for ((kind, all) in listOf(0 to s.toByteArray(Charsets.UTF_8), 2 to s.toByteArray(Charsets.UTF_16LE))) {
            for (size in 1..7) {
                val out = StringBuilder(); var off = 0L
                while (true) {
                    val data = all.copyOfRange(off.toInt(), minOf(all.size, off.toInt() + size))
                    val j = JSONObject(MemoryJson.handleRead(1, 2, AgentMessage.HandleBytes(1, kind, all.size.toLong(), off, data), null))
                    out.append(j.getString("chunk")); off = j.getLong("offset") + j.getInt("len")
                    if (!j.getBoolean("more")) break
                }
                if (size >= 4) assertEquals("kind $kind, trozos de $size", s, out.toString())  // con 1-3 bytes un emoji no cabe: avanza igual
                else assertEquals(all.size.toLong(), off)
            }
        }
    }

    @Test fun handleReadCharsFromAnOddOffsetStartsAtTheNextUnit() {
        val all = "abc".toByteArray(Charsets.UTF_16LE)
        val j = JSONObject(MemoryJson.handleRead(1, 2, AgentMessage.HandleBytes(1, 2, all.size.toLong(), 1, all.copyOfRange(1, 6)), null))
        assertEquals(2, j.getLong("offset")); assertEquals("bc", j.getString("chunk"))
    }

    @Test fun handleReadCharsTwoByteChunkFromOddOffsetMakesAlignedProgressWithoutGarbage() {
        val all = "abcd".toByteArray(Charsets.UTF_16LE)
        val j = JSONObject(MemoryJson.handleRead(1, 2, AgentMessage.HandleBytes(1, 2, all.size.toLong(), 1, all.copyOfRange(1, 3)), null))
        assertEquals("", j.getString("chunk")); assertEquals(2, j.getLong("offset") + j.getInt("len")); assertTrue(j.getBoolean("more"))  // el siguiente pedido queda alineado
    }

    private fun heapObj(handle: Long, cls: String, hash: Int, size: Long, vararg f: HeapField) =
        AgentMessage.HeapObject(1, handle, cls, hash, size, null, 0, f.toList())

    @Test fun heapJsonShape() {
        val o = heapObj(5, "com.x.Entrada", 0x1a2b, 24, HeapField("clave", "java.lang.String", WireValue.Str("k1", false)), HeapField("valor", "I", WireValue.IntV(1)))
        val j = JSONObject(MemoryJson.heap(9, "com.x.Entrada", FindResult(listOf(o), 3, false, 1_500_000)))
        assertEquals(9, j.getLong("sessionId"))
        assertEquals("com.x.Entrada", j.getString("class"))
        assertEquals(3, j.getLong("total"))
        assertFalse(j.getBoolean("truncated"))
        val a = j.getJSONArray("objects").getJSONObject(0)
        assertEquals(5, a.getLong("handle"))
        assertEquals(0x1a2b, a.getInt("hash"))
        assertEquals("k1", a.getJSONArray("fields").getJSONObject(0).getString("value"))
        assertEquals(1, a.getJSONArray("fields").getJSONObject(1).getInt("value"))
        assertEquals("java.lang.String", a.getJSONArray("fields").getJSONObject(0).getString("type"))
    }

    @Test fun valuesAsJson() {
        assertEquals("\"a\\\"b\\n\"", MemoryJson.value(WireValue.Str("a\"b\n", false)))
        assertEquals("\"com.x.Token@1a2b\"", MemoryJson.value(WireValue.Obj("com.x.Token", 0x1a2b)))
        assertEquals("\"[I[3]@ff\"", MemoryJson.value(WireValue.Arr("[I", 3, 0xff)))
        assertEquals("null", MemoryJson.value(WireValue.Null))
        assertEquals("true", MemoryJson.value(WireValue.BoolV(true)))
        assertEquals("\"NaN\"", MemoryJson.value(WireValue.DoubleV(Double.NaN)))
        assertEquals("7", MemoryJson.value(WireValue.Boxed("Ljava/lang/Integer;", WireValue.IntV(7))))
    }

    @Test fun allocFramesFormatted() {
        assertEquals("com.x.Burbuja.crear(12)", MemoryJson.frame(AllocFrame("com.x.Burbuja", "crear", 12)))
        assertEquals("com.x.A.m(pc 4)", MemoryJson.frame(AllocFrame("Lcom/x/A;", "m", 0, 4)))
        assertEquals("com.x.A.m", MemoryJson.frame(AllocFrame("com.x.A", "m", -1)))
        val run = AllocRun(0, 0, 16, 5_000_000_000, 100, 4096, 6, 0, emptyList(), listOf(AllocSiteReal("com.x.Burbuja", 6, 960, listOf(AllocFrame("com.x.Burbuja", "crear", 12)))))
        val j = JSONObject(MemoryJson.alloc(2, run))
        assertEquals(5000, j.getLong("durationMs"))
        assertEquals(100, j.getJSONObject("total").getLong("count"))
        assertEquals("com.x.Burbuja.crear(12)", j.getJSONArray("sites").getJSONObject(0).getJSONArray("frames").getString(0))
    }

    @Test fun staticsJsonUninitialized() {
        val ini = heapObj(1, "com.x.Config", 0, 4, HeapField("MODO", "java.lang.String", WireValue.Str("prueba", false))).copy(statics = true)
        val no = heapObj(2, "com.x.ConfigTardia", 0, 0).copy(statics = true)
        val j = JSONObject(MemoryJson.statics(3, listOf(ini, no), false, 0))
        assertTrue(j.getJSONArray("classes").getJSONObject(0).getBoolean("initialized"))
        assertEquals("prueba", j.getJSONArray("classes").getJSONObject(0).getJSONArray("fields").getJSONObject(0).getString("value"))
        assertFalse(j.getJSONArray("classes").getJSONObject(1).getBoolean("initialized"))
    }

    @Test fun textHitJsonShape() {
        val s = heapObj(8, "java.lang.String", 1, 40, HeapField("(posición)", "I", WireValue.IntV(30)))
        val ret = HeapRef(0, 4, "com.x.mem.Contacto", 77, "correo")
        val hit = TextHit("correo-fx@ejemplo.test", 0, 8, false, false, s, listOf(ret, HeapRef(3, 0, "java.lang.Thread", 1, "main")))
        val j = JSONObject(MemoryJson.text(1, TextSearch(0, 0, "correo", false, false, setOf(TextTarget.STRING), 2_000_000, 1, false, listOf(hit))))
        val h = j.getJSONArray("hits").getJSONObject(0)
        assertEquals("string", h.getString("kind"))
        assertEquals(30, h.getInt("offset"))
        assertEquals("correo-fx@ejemplo.test", h.getString("excerpt"))
        assertEquals("com.x.mem.Contacto", h.getJSONArray("retainers").getJSONObject(0).getString("class"))
        assertEquals("field", h.getJSONArray("retainers").getJSONObject(0).getString("kind"))
        assertEquals("thread", h.getJSONArray("retainers").getJSONObject(1).getString("kind"))
    }

    @Test fun copyJsonCyclesAndNotCopied() {
        // ret -> Perfil{ nombre, yo -> Perfil (ciclo), otro: Obj sin copiar }
        val perfil = CopyNode("Lcom/x/Perfil;", 11, null, listOf(
            CopyField("nombre", "Ljava/lang/String;", null, WireValue.Str("ana", false)),
            CopyField("yo", "Lcom/x/Perfil;", 0, WireValue.Obj("Lcom/x/Perfil;", 11)),
            CopyField("otro", "Lcom/x/Otro;", null, WireValue.Obj("Lcom/x/Otro;", 22)),
        ))
        val c = ObjCopy("ret", 0, WireValue.Obj("Lcom/x/Perfil;", 11), 0, listOf(perfil))
        val j = JSONObject(MemoryJson.copy(c) { it.removePrefix("L").removeSuffix(";").replace('/', '.') })
        val root = j.getJSONObject("root")
        assertEquals("com.x.Perfil", root.getString("class"))
        val f = root.getJSONObject("fields")
        assertEquals("ana", f.getString("nombre"))
        assertEquals("ret", f.getJSONObject("yo").getString("\$ref"))
        assertTrue(f.getJSONObject("otro").getBoolean("notCopied"))
        assertEquals(22, f.getJSONObject("otro").getInt("hash"))
    }

    @Test fun copyRendersFullBytesAsBase64NotPreview() {
        // un byte[] >32 B (clave/HMAC/entrada de hash): la copia lo rinde ENTERO en base64, no el preview de 32 B de value()
        val raw = ByteArray(80) { it.toByte() }
        val node = CopyNode("Lcom/x/Mac;", 7, null, listOf(
            CopyField("clave", "[B", null, WireValue.Bytes(raw, false, 80L)),
            CopyField("recortado", "[B", null, WireValue.Bytes(raw.copyOf(16), true, 500L)),
        ))
        val c = ObjCopy("ret", 0, WireValue.Obj("Lcom/x/Mac;", 7), 0, listOf(node))
        val f = JSONObject(MemoryJson.copy(c) { it }).getJSONObject("root").getJSONObject("fields")
        val b = f.getJSONObject("clave")
        assertTrue(raw.contentEquals(java.util.Base64.getDecoder().decode(b.getString("bytes"))))  // round-trip completo, sin recorte
        assertEquals(80, b.getInt("len")); assertEquals(80L, b.getLong("totalLen")); assertFalse(b.getBoolean("truncated"))
        val t = f.getJSONObject("recortado")  // el agente ya recortó: len < totalLen, truncated=true
        assertEquals(16, t.getInt("len")); assertEquals(500L, t.getLong("totalLen")); assertTrue(t.getBoolean("truncated"))
    }

    @Test fun hashHexAndFloats() {
        val o = heapObj(1, "com.x.A", -1, 8, HeapField("f", "F", WireValue.FloatV(1.1f)), HeapField("g", "F", WireValue.FloatV(Float.NaN)))
        val j = JSONObject(MemoryJson.obj(o))
        assertEquals("ffffffff", j.getString("hashHex"))
        assertEquals(-1, j.getInt("hash"))
        assertEquals("1.1", j.getJSONArray("fields").getJSONObject(0).get("value").toString())
        assertEquals("NaN", j.getJSONArray("fields").getJSONObject(1).getString("value"))
    }

    @Test fun refsOpenedHistoShapes() {
        val r = JSONObject(MemoryJson.refs(4, listOf(HeapRef(0, 9, "com.x.A", 0x1a, "campo")), true, 3_000_000))
        assertEquals(4, r.getLong("sessionId"))
        assertTrue(r.getBoolean("truncated"))
        assertEquals("1a", r.getJSONArray("refs").getJSONObject(0).getString("hashHex"))
        val op = JSONObject(MemoryJson.opened(4, heapObj(2, "[I", 7, 20), false, 0))
        assertEquals(2, op.getJSONObject("object").getLong("handle"))
        val h = JSONObject(MemoryJson.histo(4, 5_000_000, 10, 99, listOf(com.lordmacu.inspector.wire.HistoRow("com.x.A", 3, 48))))
        assertEquals(5.0, h.getDouble("pauseMs"), 0.01)
        assertEquals(3, h.getJSONArray("classes").getJSONObject(0).getLong("count"))
    }

    @Test fun copySharedNodeAndNotCopiedArray() {
        val shared = CopyNode("com.x.S", 5, null, emptyList())
        val root = CopyNode("com.x.R", 1, null, listOf(
            CopyField("a", "com.x.S", 1, WireValue.Obj("com.x.S", 5)),
            CopyField("b", "com.x.S", 1, WireValue.Obj("com.x.S", 5)),
            CopyField("arr", "[I", null, WireValue.Arr("[I", 3, 9)),
        ))
        val j = JSONObject(MemoryJson.copy(ObjCopy("this", 0, WireValue.Obj("com.x.R", 1), 0, listOf(root, shared))))
        val f = j.getJSONObject("root").getJSONObject("fields")
        assertEquals("com.x.S", f.getJSONObject("a").getString("class"))
        assertEquals("this.a", f.getJSONObject("b").getString("\$ref"))
        assertTrue(f.getJSONObject("arr").getBoolean("notCopied"))
        assertEquals("9", f.getJSONObject("arr").getString("hashHex"))
    }

    @Test fun capturesCarryUnverifiedHooksOnlyWhenAny() {
        val row = com.lordmacu.inspector.capture.CaptureRow(7, 100, 1, "cap.Token.read", "()V", 1, 0, 0, 0, "")
        assertTrue(!JSONObject(MemoryJson.captures(3, listOf(row), 50)).has("unverifiedHooks"))
        assertEquals("cap.Token.read", JSONObject(MemoryJson.captures(3, listOf(row), 50, setOf("cap.Token.read"))).getJSONArray("unverifiedHooks").getString(0))
    }

    @Test fun capturesAndCaptureGetShapes() {
        val row = com.lordmacu.inspector.capture.CaptureRow(7, 100, 1, "cap.Sesion.iniciar", "()Lcom/x/Token;", 1, 2, 0, 0, "ret=Token")
        val j = JSONObject(MemoryJson.captures(3, listOf(row), 1))
        assertEquals(3, j.getLong("sessionId"))
        assertTrue(j.getBoolean("truncated"))
        assertEquals(1, j.getInt("count"))
        assertEquals(7, j.getLong("next"))
        assertEquals("return", j.getJSONArray("captures").getJSONObject(0).getString("phase"))
        assertEquals(1, j.getJSONArray("captures").getJSONObject(0).getInt("tid"))
        assertTrue(JSONObject(MemoryJson.captures(3, listOf(row), 50)).isNull("next"))
        val node = CopyNode("com.x.Token", 5, null, listOf(CopyField("valor", "java.lang.String", null, WireValue.Str("tk-7f3a", false))))
        val c = com.lordmacu.inspector.capture.Capture(row, listOf(ObjCopy("ret", 0, WireValue.Obj("com.x.Token", 5), 0, listOf(node))))
        val g = JSONObject(MemoryJson.captureGet(3, c))
        assertEquals(1, g.getInt("tid"))
        assertEquals("tk-7f3a", g.getJSONArray("copies").getJSONObject(0).getJSONObject("root").getJSONObject("fields").getString("valor"))
        assertFalse(g.has("stack"))  // sin pila: no hay campo
        val withStack = JSONObject(MemoryJson.captureGet(3, c.copy(stack = listOf("com.x.Repo.leerBytes(I)[B:15", "k1.e.a(I)V:-1"))))
        assertEquals("[\"com.x.Repo.leerBytes(I)[B:15\",\"k1.e.a(I)V:-1\"]", withStack.getJSONArray("stack").toString())
        assertEquals(1, withStack.getJSONArray("copies").length())
    }
}
