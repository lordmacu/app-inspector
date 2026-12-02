package com.lordmacu.inspector.capture

import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.CopyField
import com.lordmacu.inspector.wire.CopyNode
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.*
import org.junit.Test

class CaptureIndexerTest {
    private fun f(n: String, t: String, child: Int?, v: WireValue) = CopyField(n, t, child, v)
    private val usuario = WireValue.Obj("Lcom/x/Usuario;", 1)
    private val perfil = WireValue.Obj("Lcom/x/Perfil;", 2)
    private val perms = WireValue.Arr("[Ljava/lang/String;", 2, 3)

    // arg0 = Usuario { nombre="Ana", perfil -> Perfil { permisos -> String[]{"Admin","RW"}, clave: byte[] binario, nota: byte[] UTF-8 } }
    private val arg0 = ObjCopy(
        "arg0", 0, usuario, 0, listOf(
            CopyNode("Lcom/x/Usuario;", 1, null, listOf(f("nombre", "S", null, WireValue.Str("Ana", false)), f("perfil", "P", 1, perfil))),
            CopyNode("Lcom/x/Perfil;", 2, null, listOf(
                f("permisos", "[S", 2, perms),
                f("clave", "[B", null, WireValue.Bytes(byteArrayOf(0xff.toByte(), 0x01), false, 2)),
                f("nota", "[B", null, WireValue.Bytes("Hola Ñ".toByteArray(), false, 7)),
            )),
            CopyNode("[Ljava/lang/String;", 3, 2, listOf(f("0", "S", null, WireValue.Str("Admin", false)), f("[1]", "S", null, WireValue.Str("RW", false)))),
        ),
    )
    private val ret = ObjCopy("ret", 0, WireValue.Obj("Lcom/x/Token;", 5), 0, listOf(
        CopyNode("Lcom/x/Token;", 5, null, listOf(f("valor", "S", null, WireValue.Str("tk-7f3A", false)))),
    ))

    @Test fun stringsBytesAndClassNamesIndexed() {
        val m = CaptureIndexer.texts(listOf(arg0, ret), NameResolver.Raw).toMap()
        assertEquals("tk-7f3a", m["ret.valor"]); assertEquals("com.x.token", m["ret"])
        assertEquals("ana", m["arg0.nombre"]); assertEquals("com.x.usuario", m["arg0"]); assertEquals("com.x.perfil", m["arg0.perfil"])
        assertEquals("ff01", m["arg0.perfil.clave"]) // binario → hex
        assertEquals("hola ñ", m["arg0.perfil.nota"])
    }

    @Test fun readablePaths() {
        val m = CaptureIndexer.texts(listOf(arg0), NameResolver.Raw).toMap()
        assertEquals("rw", m["arg0.perfil.permisos[1]"]); assertEquals("admin", m["arg0.perfil.permisos[0]"])
    }

    @Test fun shadowedFieldsAndBoxedAndRowCap() {
        val c = ObjCopy("this", 0, usuario, 0, listOf(CopyNode("Lcom/x/Usuario;", 1, null, listOf(
            f("id", "S", null, WireValue.Str("uno", false)), f("id", "S", null, WireValue.Str("dos", false)),
            f("n", "O", null, WireValue.Boxed("Ljava/lang/Integer;", WireValue.IntV(42))),
        ))))
        val m = CaptureIndexer.texts(listOf(c), NameResolver.Raw).toMap()
        assertEquals("uno", m["this.id"]); assertEquals("dos", m["this.id#2"])
        assertEquals("java.lang.integer", m["this.n"]); assertEquals("42", m["this.n.valor"])
        val big = ObjCopy("this", 0, usuario, 0, listOf(CopyNode("Lcom/x/Usuario;", 1, null,
            (1..CaptureIndexer.MAX_ROWS + 50).map { f("c$it", "S", null, WireValue.Str("v$it", false)) })))
        assertEquals(CaptureIndexer.MAX_ROWS, CaptureIndexer.texts(listOf(big), NameResolver.Raw).size)
    }

    @Test fun cycleDoesNotLoop() {
        val c = ObjCopy("this", 0, usuario, 0, listOf(CopyNode("Lcom/x/Usuario;", 1, null, listOf(f("yo", "U", 0, usuario)))))
        assertEquals(2, CaptureIndexer.texts(listOf(c), NameResolver.Raw).size)
    }
}
