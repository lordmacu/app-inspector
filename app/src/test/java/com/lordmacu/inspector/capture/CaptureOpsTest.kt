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
    private fun md(hash: Int) = copy("this", WireValue.Obj("Ljava/security/MessageDigest;", hash),
        listOf(CopyNode("Ljava/security/MessageDigest;", hash, null, listOf(CopyField("algorithm", "S", null, WireValue.Str("SHA-256", false))))))
    private fun key(k: String) = copy("arg0", WireValue.Obj("Ljavax/crypto/spec/SecretKeySpec;", 9),
        listOf(CopyNode("Ljavax/crypto/spec/SecretKeySpec;", 9, null, listOf(CopyField("key", "[B", null, bytes(k))))))

    /** Firma JNI a partir de los argumentos copiados (arg*): Bytes -> [B, IntV -> I salvo que sea `B` explícito; el retorno da igual. */
    private fun sigOf(copies: Array<out ObjCopy>) = "(" + copies.filter { it.step.startsWith("arg") }.joinToString("") {
        when (it.root) { is WireValue.Bytes -> "[B"; is WireValue.IntV -> "I"; is WireValue.Obj -> "Ljava/security/Key;"; else -> "Ljava/nio/ByteBuffer;" }
    } + ")V"

    private fun entry(name: String, tid: Int, vararg copies: ObjCopy, dt: Long = 10, sig: String = sigOf(copies)): Capture {
        clock += dt
        return Capture(CaptureRow(++seq, clock, tid, "cap.$name", sig, 0, 0, 0, 0, ""), copies.toList())
    }
    private fun ret(e: Capture, v: WireValue = WireValue.Void): Capture {
        clock += 1
        return Capture(CaptureRow(++seq, clock, e.row.tid, e.row.name, e.row.sig, 1, 0, 0, 0, ""), listOf(copy("ret", v)))
    }
    private fun call(name: String, tid: Int, vararg copies: ObjCopy, out: WireValue = WireValue.Void, dt: Long = 10, sig: String? = null): List<Capture> {
        val e = if (sig == null) entry(name, tid, *copies, dt = dt) else entry(name, tid, *copies, dt = dt, sig = sig)
        return listOf(e, ret(e, out))
    }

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
        assertFalse(oa.open); assertFalse(oa.inputIncomplete)
        assertEquals(caps.last().row.id, r.scannedTo)
    }

    @Test fun `doFinal con byte array hace un update anidado que no suma al input`() {
        val m = mac(1)
        val df = entry("Mac.doFinal", 10, m, copy("arg0", bytes("data")))
        val up = entry("Mac.update", 10, m, copy("arg0", bytes("data")))
        val op = CaptureOps.group(listOf(df, up, ret(up), ret(df, bytes("OUT")))).ops.single()
        assertEquals(listOf(false, true), op.steps.map { it.nested })
        assertEquals("data", String(op.input!!.data))
        assertFalse(op.open)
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

    @Test fun `operacion sin cierre sale open y sin init sale partial en un Mac`() {
        val m = mac(1)
        val ops = CaptureOps.group(call("Mac.update", 10, m, copy("arg0", bytes("a")))).ops
        assertTrue(ops.single().open); assertTrue(ops.single().partial)
        assertNull(ops.single().output)
    }

    @Test fun `un MessageDigest fresco que empieza en digest no es partial y tiene salida`() {
        val d = md(3)
        val op = CaptureOps.group(call("MessageDigest.digest", 10, d, copy("arg0", bytes("uno")), out = bytes("H"))).ops.single()
        assertFalse(op.partial); assertFalse(op.open)
        assertEquals("uno", String(op.input!!.data)); assertEquals("H", String(op.output!!.data))
    }

    @Test fun `retorno huerfano y entrada sin this van a orphans sin abortar`() {
        val orphanRet = ret(entry("Mac.doFinal", 10, mac(9)), bytes("x"))
        val caps = listOf(orphanRet) + call("Mac.reset", 10, copy("arg0", WireValue.Null)) + call("Mac.update", 10, mac(1))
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
        assertFalse(op.inputIncomplete)
    }

    @Test fun `entrada no representable marca inputIncomplete y no hay mismatch enganoso`() {
        val m = mac(1)
        // update(ByteBuffer) y una porcion que excede el prefijo capturado
        val caps = call("Mac.update", 10, m, copy("arg0", WireValue.Obj("Ljava/nio/ByteBuffer;", 5))) +
            call("Mac.update", 10, m, copy("arg0", bytes("abc")), copy("arg1", WireValue.IntV(2)), copy("arg2", WireValue.IntV(9))) +
            call("Mac.doFinal", 10, m, out = bytes("O"))
        val op = CaptureOps.group(caps).ops.single()
        assertTrue(op.inputIncomplete)
        assertNull(op.input)  // ni el prefijo entero sustituye a la porcion pedida
    }

    @Test fun `el retorno externo no se pega al doFinal interno de otra sobrecarga`() {
        val m = mac(1)
        val outer = entry("Mac.doFinal", 10, m, sig = "()[B")
        val inner = entry("Mac.doFinal_a1b2c3", 10, m, sig = "([B)[B")  // otra sobrecarga (sufijo de firma), sin retorno
        val r = CaptureOps.group(listOf(outer, inner, ret(outer, bytes("OUT"))))
        val steps = r.ops.single().steps
        assertEquals(outer.row.id + 2, steps[0].retId)
        assertTrue(steps[1].noReturn)
        assertEquals("OUT", String(r.ops.single().output!!.data))
    }

    @Test fun `la operacion se cierra al volver el doFinal, no al entrar`() {
        val m = mac(1)
        val df = entry("Mac.doFinal", 10, m)
        assertTrue(CaptureOps.group(listOf(df)).ops.single().open)  // pagina cortada tras la entrada
        assertFalse(CaptureOps.group(listOf(df, ret(df, bytes("O")))).ops.single().open)
    }

    @Test fun `continuacion de un digest en pagina siguiente es partial, un digest fresco o la primera pagina no`() {
        val d = md(3)
        val upd = call("MessageDigest.update", 10, d, copy("arg0", bytes("b")))
        assertTrue(CaptureOps.group(upd, continued = true).ops.single().partial)   // pagina 2: solo el resto + el final
        assertFalse(CaptureOps.group(upd, continued = false).ops.single().partial)  // primera pagina: empieza aqui de verdad
        val fresh = call("MessageDigest.digest", 10, d, copy("arg0", bytes("x")), out = bytes("H"))
        assertFalse(CaptureOps.group(fresh, continued = true).ops.single().partial)
        // un segundo digest de la misma instancia dentro de la pagina no es continuacion
        val two = call("MessageDigest.digest", 10, d, out = bytes("1")) + upd
        assertFalse(CaptureOps.group(two, continued = true).ops.last().partial)
    }

    @Test fun `un digest nuevo tras uno cerrado en el borde de pagina no es partial`() {
        val d = md(3)
        val prev = call("MessageDigest.update", 10, d, copy("arg0", bytes("a"))) + call("MessageDigest.digest", 10, d, out = bytes("H"))
        val closed = CaptureOps.group(prev).closed
        val next = call("MessageDigest.update", 10, d, copy("arg0", bytes("b"))) + call("MessageDigest.digest", 10, d, out = bytes("H2"))
        assertFalse(CaptureOps.group(next, continued = true, closedBefore = closed).ops.single().partial)   // la instancia ya cerró: digest nuevo
        assertTrue(CaptureOps.group(next, continued = true).ops.single().partial)                           // sin estado previo: continuación
        val open = CaptureOps.group(call("MessageDigest.update", 10, d, copy("arg0", bytes("a")))).closed
        assertTrue(CaptureOps.group(next, continued = true, closedBefore = open).ops.single().partial)       // inconcluso: continuación real
    }

    @Test fun `un update sin this antes del cursor invalida el cierre y el digest siguiente es n-a no mismatch`() {
        val d = md(3)
        // pagina previa: digest cerrado y luego un update por un overload --no-this (sin copia de this)
        val prev = call("MessageDigest.update", 10, d, copy("arg0", bytes("a"))) + call("MessageDigest.digest", 10, d, out = bytes("H")) +
            call("MessageDigest.update", 10, copy("arg0", bytes("zz")))
        val back = CaptureOps.group(prev)
        assertTrue(back.closed.isEmpty())  // el cierre ya no prueba nada
        val next = call("MessageDigest.update", 10, d, copy("arg0", bytes("b"))) + call("MessageDigest.digest", 10, d, out = bytes("H2"))
        val op = CaptureOps.group(next, continued = true, closedBefore = back.closed).ops.single()
        assertTrue(op.partial)  // recomputed: n/a en el CLI
        // el update sin this llego DESPUES del cierre: el digest ya retornado sigue completo
        assertFalse(CaptureOps.group(prev).ops.single().inputIncomplete)
    }

    @Test fun `un update sin this no se excluye por el nombre corto del gancho y el cierre posterior se conserva`() {
        val d = md(3)
        // cap.Cipher.update no prueba la familia JCA (el nombre no trae paquete): una clase de la app llamada Cipher podria extender MessageDigest
        val caps = call("MessageDigest.update", 10, d, copy("arg0", bytes("a"))) + call("Cipher.update", 10, copy("arg0", bytes("zz"))) +
            call("MessageDigest.digest", 10, d, out = bytes("H"))
        val r = CaptureOps.group(caps)
        assertTrue(r.ops.single().inputIncomplete)
        assertEquals(1, r.closed.size)  // el digest() retorno despues: borde limpio para la siguiente operacion
    }

    @Test fun `un init que vuelve limpia la entrada ciega previa, uno que lanza no, y el reset cruza una pausa`() {
        val m = mac(1)
        val blind = call("Mac.update", 10, copy("arg0", bytes("zz")))
        fun tail(dt: Long = 10) = call("Mac.update", 10, m, copy("arg0", bytes("a")), dt = dt) + call("Mac.doFinal", 10, m, out = bytes("O"))
        // init con RETURN capturado: resetea
        assertFalse(CaptureOps.group(blind + call("Mac.init", 10, m, key("k")) + tail()).ops.single().inputIncomplete)
        // init que lanzo (solo entry, sin return): no prueba ningun reset
        assertTrue(CaptureOps.group(blind + listOf(entry("Mac.init", 10, m, key("k"))) + tail()).ops.single().inputIncomplete)
        // init que volvio, pausa larga, update y doFinal: el grupo nuevo conserva el reset
        val ops = CaptureOps.group(blind + call("Mac.init", 10, m, key("k")) + tail(dt = 3_000_000_000L)).ops
        assertEquals(2, ops.size)
        assertFalse(ops.last().inputIncomplete)
    }

    @Test fun `un update ciego entre el entry y el return de un init no queda borrado por el reset`() {
        val m = mac(1)
        val e = entry("Mac.init", 10, m, key("k"))
        val seed = entry("Mac.update", 11, copy("arg0", bytes("zz")))  // el initializer sembro entrada tras resetear
        val caps = listOf(e, seed, ret(seed), ret(e)) + call("Mac.update", 10, m, copy("arg0", bytes("a"))) + call("Mac.doFinal", 10, m, out = bytes("O"))
        assertTrue(CaptureOps.group(caps).ops.single().inputIncomplete)
    }

    @Test fun `un return de init que no se puede atar a su entry no borra la historia ciega`() {
        val m = mac(1)
        val blind = call("Mac.update", 10, copy("arg0", bytes("zz")))
        val a = entry("Mac.init", 10, m, key("k"))  // A lanzo: sin return propio
        val other = entry("Mac.init", 10, m, key("k2"))  // B perdio su entry: solo llega su return
        val caps = blind + listOf(a) + call("Mac.update", 10, m, copy("arg0", bytes("a"))) + listOf(ret(other)) + call("Mac.doFinal", 10, m, out = bytes("O"))
        assertTrue(CaptureOps.group(caps).ops.single().inputIncomplete)
    }

    @Test fun `la incertidumbre de un update ciego cruza una pausa larga hasta un cierre confirmado`() {
        val d = md(3)
        // update sin this, pausa > GAP, update capturado y digest: la pausa parte el grupo pero el update ciego sigue contando
        val caps = call("MessageDigest.update", 10, copy("arg0", bytes("zz"))) +
            call("MessageDigest.update", 10, d, copy("arg0", bytes("a"))) +
            call("MessageDigest.digest", 10, d, out = bytes("H"), dt = 3_000_000_000L)
        val ops = CaptureOps.group(caps).ops
        assertEquals(2, ops.size)  // la pausa parte el grupo
        assertTrue(ops.all { it.inputIncomplete })
        // tras un cierre confirmado la siguiente operacion vuelve a ser fiable
        val after = caps + call("MessageDigest.update", 10, d, copy("arg0", bytes("b"))) + call("MessageDigest.digest", 10, d, out = bytes("H2"))
        val last = CaptureOps.group(after).ops.last()
        assertFalse(last.inputIncomplete)
    }

    @Test fun `una subclase de MessageDigest se considera compatible con un update ciego de MessageDigest`() {
        val sd = copy("this", WireValue.Obj("Lcom/x/SignatureDigest;", 8))
        val caps = call("MessageDigest.update", 10, copy("arg0", bytes("zz"))) +
            call("MessageDigest.update", 10, sd, copy("arg0", bytes("a"))) + call("MessageDigest.digest", 10, sd, out = bytes("H"))
        assertTrue(CaptureOps.group(caps).ops.single().inputIncomplete)
    }

    @Test fun `Cipher update con buffer de salida toma la entrada de los tres primeros argumentos`() {
        val c = mac(1)
        val caps = call("Mac.update", 10, c, copy("arg0", bytes("abcdef")), copy("arg1", WireValue.IntV(1)), copy("arg2", WireValue.IntV(3)),
            copy("arg3", bytes("OUTBUF")), copy("arg4", WireValue.IntV(0)), sig = "([BII[BI)I") +
            call("Mac.doFinal", 10, c, copy("arg0", bytes("xyz")), copy("arg1", WireValue.IntV(0)), copy("arg2", WireValue.IntV(3)),
                copy("arg3", bytes("OUTBUF")), sig = "([BII[B)I", out = bytes("O"))
        val op = CaptureOps.group(caps).ops.single()
        assertFalse(op.inputIncomplete)
        assertEquals("bcdxyz", String(op.input!!.data))
    }
}
