package com.lordmacu.inspector.query

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingGrantsTest {
    private var t = 0L
    private val on = HashSet<Pair<String, GrantKind>>()
    private var canNotify = true
    private val gate = GrantGate(PendingGrants({ t }, 120_000), { p, k, v -> if (v) on += p to k else on -= p to k }, { _, _ -> canNotify })
    private val K = GrantKind.CALL

    @Test fun `encender desde la PC queda pendiente y no activo`() = runBlocking {
        assertEquals(GrantGate.Outcome.PENDING, gate.set("a", K, true, fromPc = true))
        assertTrue(gate.isPending("a", K)); assertFalse("a" to K in on)
    }

    @Test fun `aceptar activa`() = runBlocking {
        gate.set("a", K, true, true)
        assertTrue(gate.confirm("a", K)); assertTrue("a" to K in on); assertFalse(gate.isPending("a", K))
    }

    @Test fun `vencido no activa`() = runBlocking {
        gate.set("a", K, true, true); t = 120_001
        assertFalse(gate.confirm("a", K)); assertFalse("a" to K in on)
    }

    @Test fun `repetir renueva el vencimiento`() = runBlocking {
        gate.set("a", K, true, true); t = 100_000; gate.set("a", K, true, true); t = 200_000
        assertTrue(gate.confirm("a", K))
    }

    @Test fun `rechazado no activa`() = runBlocking {
        gate.set("a", K, true, true); gate.reject("a", K)
        assertFalse(gate.confirm("a", K)); assertFalse("a" to K in on)
    }

    @Test fun `apagar desde la PC es inmediato y cancela lo pendiente`() = runBlocking {
        on += "a" to K; gate.set("a", K, true, true)
        assertEquals(GrantGate.Outcome.APPLIED, gate.set("a", K, false, true))
        assertFalse("a" to K in on); assertFalse(gate.isPending("a", K))
    }

    @Test fun `encender desde el propio uid es inmediato`() = runBlocking {
        assertEquals(GrantGate.Outcome.APPLIED, gate.set("a", GrantKind.INTERVENE, true, fromPc = false))
        assertTrue("a" to GrantKind.INTERVENE in on)
    }

    @Test fun `sin notificaciones no queda pendiente`() = runBlocking {
        canNotify = false
        assertEquals(GrantGate.Outcome.NO_NOTIFICATIONS, gate.set("a", K, true, true))
        assertFalse(gate.isPending("a", K)); assertFalse("a" to K in on)
    }
}
