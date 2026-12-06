package com.lordmacu.inspector.capture

import com.lordmacu.inspector.wire.CopyField
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureOpsTest {
    private var seq = 0L
    private var clock = 1000L

    private fun bytes(s: String) = WireValue.Bytes(s.toByteArray(), false, s.length.toLong())
    private fun copy(step: String, v: WireValue, nodes: List<CopyNode> = emptyList()) = ObjCopy(step, 0, v, if (nodes.isEmpty()) null else 0, nodes)
    private fun mac(hash: Int, alg: String = "HmacSHA256") = copy("this", WireValue.Obj("Ljavax/crypto/Mac;", hash),
        listOf(CopyNode("Ljavax/crypto/Mac;", hash, null, listOf(CopyField("algorithm", "S", null, WireValue.Str(alg, false))))))
    private fun key(k: String) = copy("arg0", WireValue.Obj("Ljavax/crypto/spec/SecretKeySpec;", 9),
        listOf(CopyNode("Ljavax/crypto/spec/SecretKeySpec;", 9, null, listOf(CopyField("key", "[B", null, bytes(k))))))

    private fun entry(name: String, tid: Int, vararg copies: ObjCopy, dt: Long = 10): Capture {
        clock += dt
        return Capture(CaptureRow(++seq, clock, tid, "cap.$name", "()V", 0, 0, 0, 0, ""), copies.toList())
    }
    private fun ret(name: String, tid: Int, v: WireValue = WireValue.Void): Capture {
        clock += 1
        return Capture(CaptureRow(++seq, clock, tid, "cap.$name", "()V", 1, 0, 0, 0, ""), listOf(copy("ret", v)))
    }
    private fun call(name: String, tid: Int, vararg copies: ObjCopy, out: WireValue = WireValue.Void, dt: Long = 10) =
        listOf(entry(name, tid, *copies, dt = dt), ret(name, tid, out))

    @Test fun `dos Mac intercalados en dos hilos dan dos operaciones con su salida`() {
        val a = mac(1); val b = mac(2)
        val caps = call("Mac.init", 10, a, key("k1")) + call("Mac.init", 11, b, key("k2")) +
            call("Mac.update", 10, a, copy("arg0", bytes("ab"))) + call("Mac.update", 11, b, copy("arg0", bytes("xy"))) +
            call("Mac.update", 10, a, copy("arg0", bytes("cd"))) +
            call("Mac.doFinal", 10, a, out = bytes("OUT-A")) + call("Mac.doFinal", 11, b, out = bytes("OUT-B"))
        val r = CaptureOps.group(caps)
        assertEquals(2, r.ops.size)
        val oa = r.ops.first { it.hash == 1 }
        assertEquals(listOf("init", "update", "update", "doFinal"), oa.steps.map { it.method })
        assertEquals("HmacSHA256", oa.algorithm)
        assertEquals("abcd", String(oa.input!!.data))
        assertEquals("OUT-A", String(oa.output!!.data))
        assertEquals("k1", String(oa.key!!.data))
        assertFalse(oa.open)
        assertEquals(caps.last().row.id, r.scannedTo)
    }

    @Test fun `doFinal con byte array hace un update anidado que no suma al input`() {
        val m = mac(1)
        val caps = listOf(entry("Mac.doFinal", 10, m, copy("arg0", bytes("data"))), entry("Mac.update", 10, m, copy("arg0", bytes("data"))),
            ret("Mac.update", 10), ret("Mac.doFinal", 10, bytes("OUT")))
        val op = CaptureOps.group(caps).ops.single()
        assertEquals(listOf(false, true), op.steps.map { it.nested })
        assertEquals("data", String(op.input!!.data))
    }

    @Test fun `instancia reusada tras doFinal son dos operaciones`() {
        val m = mac(1)
        val caps = call("Mac.update", 10, m, copy("arg0", bytes("a"))) + call("Mac.doFinal", 10, m, out = bytes("1")) +
            call("Mac.update", 10, m, copy("arg0", bytes("b"))) + call("Mac.doFinal", 10, m, out = bytes("2"))
        assertEquals(2, CaptureOps.group(caps).ops.size)
    }

    @Test fun `init sobre una instancia con pasos abre otra operacion`() {
        val m = mac(1)
        val caps = call("Mac.init", 10, m, key("k")) + call("Mac.update", 10, m, copy("arg0", bytes("a"))) + call("Mac.init", 10, m, key("k"))
        val ops = CaptureOps.group(caps).ops
        assertEquals(2, ops.size)
        assertTrue(ops.all { it.open })
    }

    @Test fun `mas de 2 segundos entre pasos parte la instancia`() {
        val m = mac(1)
        val caps = call("Mac.update", 10, m, copy("arg0", bytes("a"))) + call("Mac.update", 10, m, copy("arg0", bytes("b")), dt = 3_000_000_000L)
        assertEquals(2, CaptureOps.group(caps).ops.size)
    }

    @Test fun `operacion sin cierre sale open y sin init sale partial`() {
        val m = mac(1)
        val ops = CaptureOps.group(call("Mac.update", 10, m, copy("arg0", bytes("a")))).ops
        assertTrue(ops.single().open); assertTrue(ops.single().partial)
        assertNull(ops.single().output)
    }

    @Test fun `retorno huerfano y entrada sin this van a orphans sin abortar`() {
        val caps = listOf(ret("Mac.doFinal", 10, bytes("x"))) + call("Mac.reset", 10, copy("arg0", WireValue.Null)) + call("Mac.update", 10, mac(1))
        val r = CaptureOps.group(caps)
        assertEquals(listOf("retorno sin entrada", "sin copia this"), r.orphans.map { it.reason })
        assertEquals(1, r.ops.size)
    }

    @Test fun `paso sin retorno queda noReturn`() {
        val op = CaptureOps.group(listOf(entry("Mac.update", 10, mac(1)))).ops.single()
        assertTrue(op.steps.single().noReturn)
    }

    @Test fun `una clase no crypto se agrupa por instancia sin partir`() {
        fun f(h: Int) = copy("this", WireValue.Obj("Lcom/x/a;", h))
        val caps = call("a.b", 10, f(5)) + call("a.c", 10, f(5)) + call("a.b", 10, f(5)) + call("a.b", 10, f(6))
        val ops = CaptureOps.group(caps).ops
        assertEquals(listOf(3, 1), ops.map { it.steps.size })
    }

    @Test fun `update con offset y largo toma solo esa rebanada`() {
        val m = mac(1)
        val op = CaptureOps.group(call("Mac.update", 10, m, copy("arg0", bytes("abcdef")), copy("arg1", WireValue.IntV(1)), copy("arg2", WireValue.IntV(3)))).ops.single()
        assertEquals("bcd", String(op.input!!.data))
    }
}
