package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.service.CaptureLive
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.CopyField
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.HistoRow
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

private val N = NameResolver.Raw
private fun obj(sig: String, size: Long = 0) = AgentMessage.HeapObject(1, 7, sig, 1, size, null, 0, emptyList())
private fun hf(n: String, t: String, v: WireValue) = HeapField(n, t, v)

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryLogicTest {
    @Test fun bytesInSpanish() {
        assertEquals("512 B", formatBytes(512)); assertEquals("1,2 KB", formatBytes(1229))
        assertEquals("34,5 MB", formatBytes((34.5 * 1048576).toLong())); assertEquals("-2,0 KB", formatBytes(-2048))
    }

    @Test fun fieldLineForEachValueKind() {
        assertEquals("n: int = 5", fieldLine(hf("n", "I", WireValue.IntV(5)), N))
        assertEquals("clave: String = \"k1\"", fieldLine(hf("clave", "Ljava/lang/String;", WireValue.Str("k1", false)), N))
        assertEquals("x: String = null", fieldLine(hf("x", "Ljava/lang/String;", WireValue.Null), N))
        assertEquals("entradas: ArrayList → abrir", fieldLine(hf("entradas", "Ljava/util/ArrayList;", WireValue.Obj("Ljava/util/ArrayList;", 3)), N))
        assertEquals("p: String[2] → abrir", fieldLine(hf("p", "[Ljava/lang/String;", WireValue.Arr("[Ljava/lang/String;", 2, 3)), N))
        assertEquals("c: Integer = 4", fieldLine(hf("c", "Ljava/lang/Integer;", WireValue.Boxed("Ljava/lang/Integer;", WireValue.IntV(4))), N))
        assertEquals("u: int = <ilegible>", fieldLine(hf("u", "I", WireValue.Unreadable), N))
    }

    @Test fun pauseNoticeText() {
        assertEquals("La app queda en pausa mientras se recorre la memoria (la última vez: 420 ms)", pauseNotice(420_000_000))
        assertEquals("La app queda en pausa mientras se recorre la memoria", pauseNotice(null))
    }

    @Test fun navPushBackAndPath() {
        val nav = ObjectNav(); val a = obj("Lcom/x/Cache;"); val b = obj("Ljava/util/ArrayList;"); val c = obj("[Ljava/lang/Object;")
        assertNull(nav.back())
        nav.push(a); nav.push(b, "entradas"); nav.push(c, "[0]")
        assertEquals("Cache › entradas › [0]", nav.pathText)
        assertSame(b, nav.back()); assertEquals(listOf("Cache", "entradas"), nav.path)
        nav.back(); assertNull(nav.back()); assertSame(a, nav.current)
    }

    @Test fun growthRowsMarkNew() {
        val rows = growthRows(listOf(Growth("Lcom/x/Fuga;", 1000, 16384, true), Growth("Lcom/x/B;", -2, -2048, false)), N)
        assertEquals("+1000 · +16,0 KB · nueva", rows[0].text); assertTrue(rows[0].isNew)
        assertEquals("-2 · -2,0 KB", rows[1].text)
        assertEquals(1, growthRows(List(5) { Growth("L$it;", 1, it.toLong(), false) }, N, limit = 1).size)
    }

    private fun copy(): ObjCopy {
        val perfil = CopyNode("Lcom/x/Perfil;", 2, null, listOf(
            CopyField("padre", "Lcom/x/Usuario;", 0, WireValue.Obj("Lcom/x/Usuario;", 1)),
            CopyField("permisos", "[Ljava/lang/String;", null, WireValue.Arr("[Ljava/lang/String;", 2, 9)),
        ))
        val user = CopyNode("Lcom/x/Usuario;", 1, null, listOf(CopyField("perfil", "Lcom/x/Perfil;", 1, WireValue.Obj("Lcom/x/Perfil;", 2))))
        return ObjCopy("arg0", 0, WireValue.Obj("Lcom/x/Usuario;", 1), 0, listOf(user, perfil))
    }

    @Test fun copyNavFollowsChildrenAndCycles() {
        val nav = CopyNav(copy())
        assertFalse(nav.open(5)); assertTrue(nav.open(0))
        assertEquals("Lcom/x/Perfil;", nav.node!!.classSig)
        assertTrue(nav.open(0)) // ciclo: Perfil → Usuario
        assertEquals(listOf("Usuario", "perfil", "padre"), nav.path)
        assertTrue(nav.back()); assertTrue(nav.back()); assertFalse(nav.back())
    }

    @Test fun notCopiedLabel() {
        val c = copy().nodes[1]
        assertEquals("permisos: String[2] (no copiado)", copyFieldLine(c.fields[1], N))
        assertEquals("padre: Usuario → abrir", copyFieldLine(c.fields[0], N))
    }

    @Test fun staticsHeaderUninitialized() {
        assertEquals("Estáticos de Config", staticsHeader(obj("Lcom/x/Config;", size = 4)))
        assertEquals("Clase sin inicializar: sus estáticos todavía no tienen valor", staticsHeader(obj("Lcom/x/Config;", size = 1)))
    }

    @Test fun excerptMarksMatch() {
        val hit = TextHit("correo-fx@ejemplo.test", 0, 22, true, true, obj("Ljava/lang/String;"), emptyList())
        val a = excerpt(hit)
        assertEquals("…correo-fx@ejemplo.test…", a.text)
        assertEquals(1, a.spanStyles.size); assertEquals(1, a.spanStyles[0].start); assertEquals(23, a.spanStyles[0].end)
    }

    @Test fun captureSummaryShortAndCounts() {
        val tok = CopyNode("Lcom/x/Token;", 1, null, listOf(
            CopyField("valor", "Ljava/lang/String;", null, WireValue.Str("tk-7f3a", false)),
            CopyField("a", "I", null, WireValue.IntV(1)), CopyField("b", "I", null, WireValue.IntV(2)),
        ))
        val c = ObjCopy("ret", 0, WireValue.Obj("Lcom/x/Token;", 1), 0, listOf(tok))
        val utc = TimeZone.getTimeZone("UTC")
        val t = (14 * 3600 + 2 * 60 + 31) * 1000L
        assertEquals("14:02:31 · retorno · Token{valor=\"tk-7f3a\", a=1, …} · 3 omitidas",
            captureSummary(CaptureEntry(t, true, "m", c, omitted = 3), zone = utc))
        assertEquals("14:02:31 · entrada · Token{valor=\"tk-7f3a\", a=1, …} · 1 recortada",
            captureSummary(CaptureEntry(t, false, "m", c, trimmed = 1), zone = utc))
    }

    @Test fun unsupportedAndStatus() {
        assertNotNull(unsupportedMessage(0, 1)); assertNull(unsupportedMessage(1, 1)); assertTrue(statusMessage(5).contains("cortada"))
        assertEquals("301–350 de 350", pageOf(350, 9).label)
        assertEquals("recortado: hay 350", trimmedNotice(200, 350)); assertNull(trimmedNotice(3, 3))
    }

    @Test fun loaderStatesTimeoutAndCancel() = runTest {
        val seen = ArrayList<MemState<List<Int>>>()
        val l = MemLoader<List<Int>>(this, 1000) { seen.add(it) }
        l.start({ it.isEmpty() }) { MemReply(emptyList()) }; runCurrent()
        assertEquals(listOf(MemState.Loading, MemState.Empty), seen); seen.clear()
        l.start { delay(5000); MemReply(listOf(1)) }; advanceTimeBy(1500); runCurrent()
        assertEquals(MemState.Failed(TIMEOUT_MESSAGE), seen.last()); seen.clear()
        l.start { throw MemorySourceException(3) }; runCurrent()
        assertEquals(MemState.Failed(statusMessage(3)), seen.last()); seen.clear()
        l.start { throw MemorySourceException(6, "La clase no está cargada en la app") }; runCurrent()
        assertEquals(MemState.Failed("La clase no está cargada en la app"), seen.last()); seen.clear()
        l.start { delay(500); MemReply(listOf(1), truncated = true) }; l.start { MemReply(listOf(2)) }; runCurrent()
        assertEquals(MemState.Data(listOf(2)), seen.last())
    }

    @Test fun loaderIgnoresSupersededAndGenericFailure() = runTest {
        val seen = ArrayList<MemState<List<Int>>>()
        val l = MemLoader<List<Int>>(this, 10_000) { seen.add(it) }
        l.start { delay(100); MemReply(listOf(1)) }
        l.start { delay(200); MemReply(listOf(2)) }
        advanceTimeBy(1000); runCurrent()
        assertEquals(listOf(MemState.Loading, MemState.Loading, MemState.Data(listOf(2))), seen); seen.clear()
        l.start { error("boom") }; runCurrent()
        assertEquals(MemState.Failed(GENERIC_ERROR), seen.last()); seen.clear()
        l.start { MemReply(listOf(1), truncated = true) }; runCurrent()
        assertEquals(MemState.Data(listOf(1), statusMessage(5)), seen.last()); seen.clear()
        l.start { MemReply(listOf(1), total = 5) }; runCurrent()
        assertEquals(MemState.Data(listOf(1), "recortado: hay 5"), seen.last())
    }

    @Test fun listsAndOptions() {
        val rows = listOf(HistoRow("Lcom/x/A;", 1, 10), HistoRow("Lcom/x/Big;", 2, 5000))
        assertEquals(listOf("com.x.Big", "com.x.A"), histoRows(rows, N).map { it.name })
        assertEquals(listOf("com.x.A"), histoRows(rows, N, "a", 1).map { it.name }.filter { it == "com.x.A" })
        assertEquals(1, histoRows(rows, N, limit = 1).size)
        assertEquals("Hilo", refLine(HeapRef(3, 0, "", 0, ""), N))
        assertEquals("Cache.entradas", refLine(HeapRef(0, 5, "Lcom/x/Cache;", 1, "entradas"), N))
        assertEquals("0", pageOf(0, 0).label); assertEquals(1, pageOf(5, 0, 0).to)
        assertEquals(7, TextOptions("a", inString = true, inChars = true, inBytes = true).where)
        assertEquals(5, TextOptions("a", inChars = false).where)
        assertFalse(TextOptions("a", inString = false, inChars = false, inBytes = false).valid)
        assertTrue(TextOptions("de ad", hex = true).valid); assertFalse(TextOptions("abc", hex = true).valid)
        assertFalse(TextOptions("zz", hex = true).valid)
    }

    @Test fun upsertConfigReplacesSameKeyAndEditedOne() {
        val a = com.lordmacu.inspector.capture.CaptureConfig("com.x.A", "m")
        val b = com.lordmacu.inspector.capture.CaptureConfig("com.x.B", "n")
        assertEquals(listOf(b, a.copy(depth = 5)), upsertConfig(listOf(a, b), null, a.copy(depth = 5)))
        // Editar y cambiar el método: la vieja desaparece.
        assertEquals(listOf(b, a.copy(realMethod = "z")), upsertConfig(listOf(a, b), a, a.copy(realMethod = "z")))
    }

    @Test fun captureDraftFromTraceMethodUsesRealNames() {
        val c = captureDraft(AgentMessage.MethodDef(1, "Lcom/x/Sesion;", "iniciar", "(Ljava/lang/String;I)V"), NameResolver.Raw)
        assertEquals(Triple("com.x.Sesion", "iniciar", "(Ljava/lang/String;I)V"), Triple(c.realClass, c.realMethod, c.realSig))
    }

    @Test fun captureLiveTextShowsCounters() {
        assertEquals("instalada · omitidas 3 · recortadas 1 · guardadas 20", captureLiveText(CaptureLive(0, 3, 1, 20)))
        assertEquals("no disponible: Relanza", captureLiveText(CaptureLive(2, note = "Relanza")))
        assertTrue(captureLiveText(null).startsWith("pendiente"))
    }
}
