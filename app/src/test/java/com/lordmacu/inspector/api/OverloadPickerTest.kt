package com.lordmacu.inspector.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OverloadPickerTest {
    private fun c(sig: String, static: Boolean = true, name: String = "sumar") = Candidate("Lx/C;", name, sig, static, name)
    private val ints = listOf(JsonValue.JInt(2), JsonValue.JInt(3))

    @Test fun byArity() {
        val cands = listOf(c("(I)I"), c("(II)I"), c("(III)I"))
        assertEquals("(II)I", OverloadPicker.pick(cands, ints, true).sig)
        try { OverloadPicker.pick(cands, listOf(JsonValue.JInt(1), JsonValue.JInt(2), JsonValue.JInt(3), JsonValue.JInt(4)), true); fail() } catch (e: ApiException) {
            assertTrue(e.message, e.message!!.startsWith("Ninguna sobrecarga acepta 4 argumento(s)"))
        }
    }

    @Test fun intVsLongByJson() {
        val cands = listOf(c("(JJ)J"), c("(II)I"))
        assertEquals("(II)I", OverloadPicker.pick(cands, ints, true).sig)
        // un número que no cabe en int solo encaja con long
        assertEquals("(JJ)J", OverloadPicker.pick(cands, listOf(JsonValue.JInt(2), JsonValue.JInt(3_000_000_000L)), true).sig)
        // con la firma pedida, esa
        assertEquals("(JJ)J", OverloadPicker.pick(cands, ints, true, sig = "(JJ)J").sig)
    }

    @Test fun ambiguousListsCandidates() {
        val cands = listOf(c("(IJ)V", name = "f"), c("(JI)V", name = "f"))
        try { OverloadPicker.pick(cands, ints, true); fail() } catch (e: ApiException) {
            val m = e.message!!
            assertTrue(m, m.startsWith("Hay varias sobrecargas: "))
            assertTrue(m, m.contains("f(IJ)V") && m.contains("f(JI)V"))
        }
    }

    @Test fun staticPreferredWhenNoReceiver() {
        val cands = listOf(c("(II)I", static = false), c("(II)I", static = true))
        assertTrue(OverloadPicker.pick(cands, ints, wantStatic = true).isStatic)
        assertEquals(false, OverloadPicker.pick(cands, ints, wantStatic = false).isStatic)
        // solo de instancia y sin receptor: se explica
        try { OverloadPicker.pick(listOf(c("(II)I", static = false)), ints, true); fail() } catch (e: ApiException) {
            assertTrue(e.message, e.message!!.contains("--on"))
        }
    }

    @Test fun typesDecideStringVsNumber() {
        val cands = listOf(c("(Ljava/lang/String;)V"), c("(I)V"))
        assertEquals("(I)V", OverloadPicker.pick(cands, listOf(JsonValue.JInt(1)), true).sig)
        assertEquals("(Ljava/lang/String;)V", OverloadPicker.pick(cands, listOf(JsonValue.JStr("x")), true).sig)
        assertEquals("(Lx/C;)V", OverloadPicker.pick(listOf(c("(Ljava/lang/String;)V"), c("(Lx/C;)V")), listOf(JsonValue.JStr("#12")), true).sig)
    }

    @Test fun inheritedDuplicateCountsOnce() {
        val a = c("(II)I").copy(classSig = "Lx/Sub;")
        val b = c("(II)I").copy(classSig = "Lx/Base;")
        assertEquals("Lx/Sub;", OverloadPicker.pick(listOf(a, b), ints, true).classSig)
    }
}
