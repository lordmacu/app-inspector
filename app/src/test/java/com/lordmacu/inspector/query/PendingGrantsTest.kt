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

    @Test fun `encender desde la PC se aplica de inmediato sin pendiente ni aviso`() = runBlocking {
        canNotify = false
        assertEquals(GrantGate.Outcome.APPLIED, gate.set("a", K, true, fromPc = true))
        assertTrue("a" to K in on); assertFalse(gate.isPending("a", K))
    }

    @Test fun `apagar desde la PC es inmediato y cancela lo pendiente`() = runBlocking {
        on += "a" to K
        assertEquals(GrantGate.Outcome.APPLIED, gate.set("a", K, false, true))
        assertFalse("a" to K in on); assertFalse(gate.isPending("a", K))
    }

    @Test fun `encender desde el propio uid es inmediato`() = runBlocking {
        assertEquals(GrantGate.Outcome.APPLIED, gate.set("a", GrantKind.INTERVENE, true, fromPc = false))
        assertTrue("a" to GrantKind.INTERVENE in on)
    }
}
