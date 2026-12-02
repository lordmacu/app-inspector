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
}
