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

    /** Lo abierto según los cambios emitidos (lo que se guarda en el almacén): «actual» = todo lo abierto, como en `ctl screen`. */
    private val open = LinkedHashMap<Long, ScreenSpan>()

    private fun apply(ch: List<ScreenChange>) = ch.also {
        for (c in it) when (c) { is ScreenChange.Open -> open[c.span.id] = c.span; is ScreenChange.Close -> open.remove(c.id) }
    }

    private fun ev(name: String, vararg v: WireValue, seq: Long = clock): List<ScreenChange> =
        apply(t.feed(AgentMessage.Hook(++clock, 1, ids.indexOf(name), 0, 0, v.toList()), seq))

    private fun names() = open.values.map { it.name }

    @Test fun activityResumePauseOpensAndCloses() {
        val o = ev("activity.resume", obj("a/A", 1), seq = 5).single() as ScreenChange.Open
        assertEquals(ScreenSpan(1, ScreenKind.ACTIVITY, "a.A", 1, null, 1, null, 5, null), o.span)
        assertEquals(listOf("a.A"), names())
        assertEquals(listOf(ScreenChange.Close(1, 2, 9)), ev("activity.pause", obj("a/A", 1), seq = 9))
        assertTrue(open.isEmpty())
    }

    @Test fun fragmentClosesWithItsActivity() {
        ev("activity.resume", obj("a/A", 1)); ev("fragment.resume", obj("f/F", 2), WireValue.Null, WireValue.IntV(0))
        assertEquals(1L, open.getValue(2L).parentId)  // el fragmento cuelga de su Activity
        val ch = ev("activity.pause", obj("a/A", 1))
        assertEquals(setOf(1L, 2L), ch.map { (it as ScreenChange.Close).id }.toSet())
        assertTrue(open.isEmpty())
    }

    @Test fun navPushPushPopReopensPrevious() {
        ev("activity.resume", obj("a/A", 1))
        ev("nav.push", WireValue.Str("inicio", false), WireValue.IntV(1))
        val push2 = ev("nav.push", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        assertEquals(2, push2.size)  // cierra inicio, abre detalle
        assertEquals(listOf("a.A", "detalle/{id}"), names())
        val pop = ev("nav.pop", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        assertTrue(pop[0] is ScreenChange.Close)
        assertEquals("inicio", ((pop[1]) as ScreenChange.Open).span.name)
        assertEquals(listOf("a.A", "inicio"), names())
    }

    @Test fun dialogOverlayKeepsFragmentOpen() {
        ev("activity.resume", obj("a/A", 1)); ev("fragment.resume", obj("f/F", 2))
        ev("dialog.show", obj("d/D", 3), WireValue.BoolV(false))
        assertEquals(listOf("a.A", "f.F", "d.D"), names())
        ev("dialog.show", obj("d/D", 3), WireValue.BoolV(true))  // ya mostrado: no hace nada
        assertEquals(listOf("a.A", "f.F", "d.D"), names())
        ev("dialog.dismiss", obj("d/D", 3), WireValue.BoolV(true))
        assertEquals(listOf("a.A", "f.F"), names())
    }

    /** Review Focus 5: el pause de A llega desde otro hilo después del resume de B. */
    @Test fun pauseOfAArrivesAfterResumeOfB() {
        ev("activity.resume", obj("a/A", 1))
        ev("activity.resume", obj("b/B", 2))
        val ch = ev("activity.pause", obj("a/A", 1))
        assertEquals(listOf(ScreenChange.Close(1, clock, clock - 1)), ch)
        assertEquals(listOf("b.B"), names())
        assertEquals(2L, open.values.single().id)
    }

    @Test fun closeAllClosesEverythingAndWindowsDieWithDestroy() {
        ev("activity.resume", obj("a/A", 1))
        ev("window.add", obj("w/W", 9), WireValue.IntV(2), WireValue.Str("aviso", false))
        ev("activity.pause", obj("a/A", 1))
        assertEquals(listOf("aviso"), names())
        assertEquals(1, t.closeAll(50, 60).size)  // la ventana sigue abierta tras el pause
    }

    @Test fun untitledWindowIsNamedByItsType() {
        ev("activity.resume", obj("a/A", 1))
        ev("window.add", obj("w/W", 9), WireValue.IntV(2), WireValue.Str("", false))
        assertEquals(listOf("a.A", "w.W (tipo 2)"), names())
    }

    @Test fun navPopUpToTruncatesStackAndReopensBase() {
        ev("activity.resume", obj("a/A", 1))
        for ((r, i) in listOf("inicio" to 1, "lista" to 2, "detalle" to 3)) ev("nav.push", WireValue.Str(r, false), WireValue.IntV(i))
        assertEquals(listOf("a.A", "detalle"), names())
        val ch = ev("nav.pop", WireValue.Str("lista", false), WireValue.IntV(2))
        assertEquals(listOf("a.A", "inicio"), names())
        assertEquals(2, ch.size)  // cierra detalle, reabre inicio
        assertEquals(1L, open.values.last().objId)  // conserva el id de destino
    }

    @Test fun sameDestinationPushedTwiceKeepsDetalleAfterPop() {
        ev("activity.resume", obj("a/A", 1))
        ev("nav.push", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        ev("nav.push", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        ev("nav.pop", WireValue.Str("detalle/{id}", false), WireValue.IntV(2))
        assertEquals(listOf("a.A", "detalle/{id}"), names())
    }

    @Test fun destroyClosesLeakedDialogOfAlreadyPausedActivity() {
        ev("activity.resume", obj("a/A", 1))
        ev("dialog.show", obj("d/D", 3), WireValue.BoolV(false))
        ev("activity.pause", obj("a/A", 1))
        assertEquals(listOf("d.D"), names())  // el diálogo sobrevive al pause
        ev("activity.destroy", obj("a/A", 1))
        assertTrue(open.isEmpty())
    }

    @Test fun resumeOlderThanLastPauseIsIgnored() {
        ev("activity.pause", obj("a/A", 1))
        apply(t.feed(AgentMessage.Hook(0, 1, ids.indexOf("activity.resume"), 0, 0, listOf(obj("a/A", 1))), 0))
        assertTrue(open.isEmpty())
    }
}
