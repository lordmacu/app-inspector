package com.lordmacu.inspector.screens

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTrackerTest {
    private val t = ScreenTracker()
    private val ids = listOf(
        "activity.create", "activity.resume", "activity.pause", "activity.destroy", "dialog.show", "dialog.dismiss",
        "window.add", "window.remove", "fragment.resume", "fragment.pause", "nav.push", "nav.pop",
    )
    private var clock = 0L

    init { ids.forEachIndexed { i, n -> t.onDef(AgentMessage.HookDef(i, "screen", n)) } }

    private fun obj(cls: String, h: Int) = WireValue.Obj("L$cls;", h)

    private fun ev(name: String, vararg v: WireValue, seq: Long = clock): List<ScreenChange> =
        t.feed(AgentMessage.Hook(++clock, 1, ids.indexOf(name), 0, 0, v.toList()), seq)

    private fun names() = t.current().map { it.name }

    @Test fun activityResumePauseOpensAndCloses() {
        val o = ev("activity.resume", obj("a/A", 1), seq = 5).single() as ScreenChange.Open
        assertEquals(ScreenSpan(1, ScreenKind.ACTIVITY, "a.A", 1, null, 1, null, 5, null), o.span)
        assertEquals(listOf("a.A"), names())
        assertEquals(listOf(ScreenChange.Close(1, 2, 9)), ev("activity.pause", obj("a/A", 1), seq = 9))
        assertTrue(t.current().isEmpty())
    }

    @Test fun fragmentClosesWithItsActivity() {
        ev("activity.resume", obj("a/A", 1)); ev("fragment.resume", obj("f/F", 2), WireValue.Null, WireValue.IntV(0))
        assertEquals(2L, t.current().single().id)  // el fragmento es el más específico
        val ch = ev("activity.pause", obj("a/A", 1))
        assertEquals(setOf(1L, 2L), ch.map { (it as ScreenChange.Close).id }.toSet())
        assertTrue(t.current().isEmpty())
    }

    @Test fun navPushPushPopReopensPrevious() {
        ev("activity.resume", obj("a/A", 1))
        ev("nav.push", WireValue.Str("inicio", false), WireValue.IntV(1))
        val push2 = ev("nav.push", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        assertEquals(2, push2.size)  // cierra inicio, abre detalle
        assertEquals(listOf("detalle/{id}"), names())
        val pop = ev("nav.pop", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        assertTrue(pop[0] is ScreenChange.Close)
        assertEquals("inicio", ((pop[1]) as ScreenChange.Open).span.name)
        assertEquals(listOf("inicio"), names())
    }

    @Test fun dialogOverlayKeepsFragmentOpen() {
        ev("activity.resume", obj("a/A", 1)); ev("fragment.resume", obj("f/F", 2))
        ev("dialog.show", obj("d/D", 3), WireValue.BoolV(false))
        assertEquals(listOf("f.F", "d.D"), names())
        ev("dialog.show", obj("d/D", 3), WireValue.BoolV(true))  // ya mostrado: no hace nada
        assertEquals(listOf("f.F", "d.D"), names())
        ev("dialog.dismiss", obj("d/D", 3), WireValue.BoolV(true))
        assertEquals(listOf("f.F"), names())
    }

    /** Review Focus 5: el pause de A llega desde otro hilo después del resume de B. */
    @Test fun pauseOfAArrivesAfterResumeOfB() {
        ev("activity.resume", obj("a/A", 1))
        ev("activity.resume", obj("b/B", 2))
        val ch = ev("activity.pause", obj("a/A", 1))
        assertEquals(listOf(ScreenChange.Close(1, clock, clock - 1)), ch)
        assertEquals(listOf("b.B"), names())
        assertEquals(2L, t.current().single().id)
    }

    @Test fun currentPrefersNavThenFragmentThenActivity() {
        ev("activity.resume", obj("a/A", 1))
        assertEquals(listOf("a.A"), names())
        ev("fragment.resume", obj("f/F", 2))
        assertEquals(listOf("f.F"), names())
        ev("nav.push", WireValue.Str("ruta", false), WireValue.IntV(7))
        assertEquals(listOf("ruta"), names())
    }

    @Test fun closeAllClosesEverythingAndWindowsDieWithDestroy() {
        ev("activity.resume", obj("a/A", 1))
        ev("window.add", obj("w/W", 9), WireValue.IntV(2), WireValue.Str("aviso", false))
        ev("activity.pause", obj("a/A", 1))
        assertEquals(1, t.closeAll(50, 60).size)  // la ventana sigue abierta tras el pause
    }

    @Test fun navPopUpToTruncatesStackAndReopensBase() {
        ev("activity.resume", obj("a/A", 1))
        for ((r, i) in listOf("inicio" to 1, "lista" to 2, "detalle" to 3)) ev("nav.push", WireValue.Str(r, false), WireValue.IntV(i))
        assertEquals(listOf("detalle"), names())
        val ch = ev("nav.pop", WireValue.Str("lista", false), WireValue.IntV(2))
        assertEquals(listOf("inicio"), names())
        assertEquals(2, ch.size)  // cierra detalle, reabre inicio
        assertEquals(1L, t.current().single().objId)  // conserva el id de destino
    }

    @Test fun sameDestinationPushedTwiceKeepsDetalleAfterPop() {
        ev("activity.resume", obj("a/A", 1))
        ev("nav.push", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        ev("nav.push", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        ev("nav.pop", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        assertEquals(listOf("detalle/{id}"), names())
    }

    @Test fun destroyClosesLeakedDialogOfAlreadyPausedActivity() {
        ev("activity.resume", obj("a/A", 1))
        ev("dialog.show", obj("d/D", 3), WireValue.BoolV(false))
        ev("activity.pause", obj("a/A", 1))
        assertEquals(listOf("d.D"), names())  // el diálogo sobrevive al pause
        ev("activity.destroy", obj("a/A", 1))
        assertTrue(t.current().isEmpty())
    }

    @Test fun resumeOlderThanLastPauseIsIgnored() {
        ev("activity.pause", obj("a/A", 1))
        t.feed(AgentMessage.Hook(0, 1, ids.indexOf("activity.resume"), 0, 0, listOf(obj("a/A", 1))), 0)
        assertTrue(t.current().isEmpty())
    }
}
