package com.lordmacu.inspector.query

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryProtocolTest {
    @Test fun parsesMethodsLive() {
        assertEquals(QueryRequest.MethodsLive("com.x"), QueryProtocol.parse("methods-live com.x"))
        assertEquals(QueryRequest.MethodsLive("com.x", 5, 50), QueryProtocol.parse("methods-live com.x --after 5 --limit 50"))
        assertNull(QueryProtocol.parse("methods-live com.x --bogus 1"))  // token desconocido
        assertNull(QueryProtocol.parse("methods-live com.x --after x")) // --after no numérico
    }

    @Test fun parsesTraceSet() {
        assertEquals(QueryRequest.TraceSet("com.x", true, emptyList(), emptyList()), QueryProtocol.parse("trace-set com.x --on"))
        assertEquals(QueryRequest.TraceSet("com.x", false, emptyList(), emptyList()), QueryProtocol.parse("trace-set com.x --off"))
        assertEquals(QueryRequest.TraceSet("com.x", null, listOf("io.a.", "io.b."), listOf("io.c.")), QueryProtocol.parse("trace-set com.x --include io.a.,io.b. --exclude io.c."))
        assertEquals(QueryRequest.TraceSet("com.x", true, listOf("io.a."), emptyList()), QueryProtocol.parse("trace-set com.x --on --include io.a."))
        assertTrue(QueryProtocol.parse("trace-set com.x --on --off") is QueryRequest.Invalid)   // excluyentes
        assertTrue(QueryProtocol.parse("trace-set com.x") is QueryRequest.Invalid)               // ni on/off ni filtros
        assertEquals(QueryRequest.TraceSet("com.x", null, listOf("a"), emptyList()), QueryProtocol.parse("trace-set com.x --include a,,"))  // sin prefijos vacíos
    }

    @Test fun parsesScreenUiMappingLaunch() {
        assertEquals(QueryRequest.Screen("com.x"), QueryProtocol.parse("screen com.x"))
        assertEquals(QueryRequest.Ui("com.x"), QueryProtocol.parse("ui com.x"))
        assertEquals(QueryRequest.MappingPut("com.x", "1.0", 10), QueryProtocol.parse("mapping com.x 1.0 10"))
        assertEquals(QueryRequest.Launch("com.x", true), QueryProtocol.parse("launch com.x 1"))
        assertEquals(QueryRequest.Launch("com.x", true, traceMain = true), QueryProtocol.parse("launch com.x 1 1"))
        assertEquals(QueryRequest.Launch("com.x", false, traceMain = false), QueryProtocol.parse("launch com.x 0 0"))
        assertNull(QueryProtocol.parse("launch com.x 1 2"))
        assertNull(QueryProtocol.parse("launch com.x"))           // sin token de traza: antes IndexOutOfBounds
        assertNull(QueryProtocol.parse("launch com.x 1 memcap=")) // valor vacío
        assertEquals(1_000_000_000_000L, (QueryProtocol.parse("trace com.x live --since-ms 9223372036854775807") as QueryRequest.Trace).sinceMs)
        assertEquals(QueryRequest.Launch("com.x", true, nativeTls = true), QueryProtocol.parse("launch com.x 1 nativetls=1"))
        assertEquals(null, QueryProtocol.parse("launch com.x 1 nativetls=0"))
        assertEquals(QueryRequest.Launch("com.x", true, traceMain = true, nativeTls = true), QueryProtocol.parse("launch com.x 1 1 nativetls=1"))
        assertEquals(QueryRequest.Launch("com.x", false, late = true), QueryProtocol.parse("launch com.x 0 late=1"))
        assertEquals(QueryRequest.Launch("com.x", true, nativeTls = true, late = true), QueryProtocol.parse("launch com.x 1 nativetls=1 late=1"))
        assertEquals(null, QueryProtocol.parse("launch com.x 1 late=0"))    // solo late=1
        assertNull(QueryProtocol.parse("launch com.x 1 late=1 bogus=1"))    // sigue rechazando tokens desconocidos
        // procs= (hijos a grabar) y webviewdbg=1, en cualquier orden
        assertEquals(QueryRequest.Launch("com.x", true, procs = listOf("com.x:a", "com.x:b"), webviewDbg = true), QueryProtocol.parse("launch com.x 1 webviewdbg=1 procs=com.x:a,com.x:b"))
        assertEquals(QueryRequest.Launch("com.x", true, memCap = "libm.so", procs = listOf("com.x:a")), QueryProtocol.parse("launch com.x 1 procs=com.x:a memcap=libm.so"))
        assertNull(QueryProtocol.parse("launch com.x 1 procs="))                // vacío
        assertNull(QueryProtocol.parse("launch com.x 1 procs=com.y:a"))         // de otra app
        assertNull(QueryProtocol.parse("launch com.x 1 procs=com.x"))           // el principal no es un hijo
        assertNull(QueryProtocol.parse("launch com.x 1 procs=com.x:a,com.x:a")) // repetido
        assertNull(QueryProtocol.parse("launch com.x 1 procs=" + (1..9).joinToString(",") { "com.x:p$it" }))  // más de 8
        assertNull(QueryProtocol.parse("launch com.x 1 webviewdbg=0"))
        assertNull(QueryProtocol.parse("sh -c ls"))
        assertNull(QueryProtocol.parse("screen"))
    }

    @Test fun parsesClasses() {
        assertEquals(QueryRequest.Classes("com.x", "okhttp3.Interceptor", null, false, 0, 200), QueryProtocol.parse("classes com.x --implements okhttp3.Interceptor"))
        assertEquals(QueryRequest.Classes("com.x", null, "[B", true, 5, 50), QueryProtocol.parse("classes com.x --returns [B --in-app --from 5 --max 50"))
        assertEquals(QueryRequest.Classes("com.x", null, null, true, 0, 200, "android.app.Activity"), QueryProtocol.parse("classes com.x --assignable-to android.app.Activity --in-app"))
        assertEquals(QueryRequest.Classes("com.x", null, null, true, 0, 200, null, null, "retrofit2.http."), QueryProtocol.parse("classes com.x --annotated retrofit2.http. --in-app"))
        assertEquals(QueryRequest.Classes("com.x", null, null, true, 0, 200, null, null, null, true), QueryProtocol.parse("classes com.x --all --in-app"))
        assertEquals(QueryRequest.Classes("com.x", null, null, true, 0, 200, null, null, null, true), QueryProtocol.parse("classes com.x --all"))  // --all fuerza --in-app
        assertTrue(QueryProtocol.parse("classes com.x --all --implements a.B") is QueryRequest.Invalid)  // --all es excluyente
        assertTrue(QueryProtocol.parse("classes com.x --annotated Firma --returns [B") is QueryRequest.Invalid)  // excluyentes
        assertTrue(QueryProtocol.parse("classes com.x --assignable-to a.B --implements a.C") is QueryRequest.Invalid)
        assertTrue(QueryProtocol.parse("classes com.x") is QueryRequest.Invalid)                             // ni implements ni returns
        assertTrue(QueryProtocol.parse("classes com.x --implements a.B --returns [B") is QueryRequest.Invalid) // ambos
        assertNull(QueryProtocol.parse("classes com.x --implements a.B --max abc"))                           // --max no numérico → rechazo
    }

    @Test fun versionIsPercentDecoded() {
        assertEquals(QueryRequest.MappingPut("com.x", "1.0+12 beta", 5), QueryProtocol.parse("mapping com.x 1.0%2B12%20beta 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%2 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%-1 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%+1 5"))
        assertNull(QueryProtocol.parse("mapping com.x 1%0A 5"))
    }

    @Test fun invalidPackageRejected() {
        assertNull(QueryProtocol.parse("screen ../etc"))
        assertNull(QueryProtocol.parse("ui com.x;reboot"))
        assertNull(QueryProtocol.parse("mapping com.x ../v 10"))
    }

    @Test fun mappingOver200MiBRejected() {
        assertNull(QueryProtocol.parse("mapping com.x 1 ${(200L shl 20) + 1}"))
        assertNull(QueryProtocol.parse("mapping com.x 1 0"))
        assertEquals(QueryRequest.MappingPut("com.x", "1", 200L shl 20), QueryProtocol.parse("mapping com.x 1 ${200L shl 20}"))
    }

    @Test fun sessionsParses() {
        assertEquals(QueryRequest.Sessions("com.x"), QueryProtocol.parse("sessions com.x"))
        assertNull(QueryProtocol.parse("sessions ../x"))
        assertNull(QueryProtocol.parse("import com.x 10"))
    }

    @Test fun okFrameHasExactLength() {
        val json = "{\"a\":\"ñ\"}".toByteArray()
        assertArrayEquals("ok ${json.size}\n".toByteArray() + json, QueryProtocol.ok(json))
        assertEquals("err uno dos\n", String(QueryProtocol.err("uno\ndos")))
    }

    @Test fun exceptionsParses() {
        assertEquals(QueryRequest.Exceptions("com.x", null), QueryProtocol.parse("exceptions com.x live"))
        assertEquals(QueryRequest.Exceptions("com.x", 12), QueryProtocol.parse("exceptions com.x 12"))
        assertNull(QueryProtocol.parse("exceptions com.x 0"))
        assertNull(QueryProtocol.parse("exceptions com.x -1"))
        assertNull(QueryProtocol.parse("exceptions com.x latest"))
        assertNull(QueryProtocol.parse("exceptions com.x"))
        assertNull(QueryProtocol.parse("exceptions ../x live"))
    }

    @Test fun followParses() {
        assertEquals(QueryRequest.Follow("com.x", null, -12345, null), QueryProtocol.parse("follow com.x live -12345"))
        assertEquals(QueryRequest.Follow("com.x", 3, 77, null), QueryProtocol.parse("follow com.x 3 77"))
        assertEquals(QueryRequest.Follow("com.x", null, null, "com.a.Steps.parse"), QueryProtocol.parse("follow com.x live --method com.a.Steps.parse --ret"))
        assertEquals(QueryRequest.Follow("com.x", 2, null, "a.b\$C.m"), QueryProtocol.parse("follow com.x 2 --method a.b\$C.m --ret"))
    }

    @Test fun followRejectsBadTokens() {
        assertNull(QueryProtocol.parse("follow ../x live 1"))
        assertNull(QueryProtocol.parse("follow com.x latest 1"))
        assertNull(QueryProtocol.parse("follow com.x 0 1"))
        assertNull(QueryProtocol.parse("follow com.x live abc"))
        assertNull(QueryProtocol.parse("follow com.x live 99999999999"))
        assertNull(QueryProtocol.parse("follow com.x live --method a;b --ret"))
        assertNull(QueryProtocol.parse("follow com.x live --method a.b"))
        assertNull(QueryProtocol.parse("follow com.x live 1 2"))
    }

    @Test fun snapshotAndShotParse() {
        assertEquals(QueryRequest.Snapshot("com.x"), QueryProtocol.parse("snapshot com.x"))
        assertEquals(QueryRequest.Shot("com.x", 7), QueryProtocol.parse("shot com.x 7"))
        assertNull(QueryProtocol.parse("shot com.x"))
        assertNull(QueryProtocol.parse("shot com.x -1"))
        assertNull(QueryProtocol.parse("shot com.x ../1"))
        assertNull(QueryProtocol.parse("snapshot com.x extra"))
    }

    @Test fun uiTapAndInputParse() {
        assertEquals(QueryRequest.UiTap("com.x", "com.x:id/boton", null), QueryProtocol.parse("ui-tap com.x --view com.x:id/boton"))
        assertEquals(QueryRequest.UiTap("com.x", null, 7), QueryProtocol.parse("ui-tap com.x --id 7"))
        assertEquals(QueryRequest.UiTap("com.x", null, 7, long = true), QueryProtocol.parse("ui-tap com.x --id 7 --long"))  // pulsación larga
        // exactamente uno de --view / --id
        assertTrue(QueryProtocol.parse("ui-tap com.x") is QueryRequest.Invalid)
        assertTrue(QueryProtocol.parse("ui-tap com.x --view a --id 1") is QueryRequest.Invalid)
        assertNull(QueryProtocol.parse("ui-tap com.x --id -1"))
        assertEquals(QueryRequest.UiInput("com.x", null, "ab", null), QueryProtocol.parse("ui-input com.x --text ab"))
        // 300 caracteres (no unidades UTF-16): 300 emoji caben (con %XX x4 = 3600), 301 no
        fun emoji(n: Int) = "%F0%9F%98%80".repeat(n)
        assertTrue(QueryProtocol.parse("ui-input com.x --text ${emoji(300)}") is QueryRequest.UiInput)
        assertTrue(QueryProtocol.parse("ui-input com.x --text ${emoji(301)}") !is QueryRequest.UiInput)
        // %XX se decodifica (a%20b -> "a b")
        assertEquals(QueryRequest.UiInput("com.x", "com.x:id/e", "a b", "enter"), QueryProtocol.parse("ui-input com.x --view com.x:id/e --text a%20b --key enter"))
        assertEquals(QueryRequest.UiInput("com.x", null, null, "back"), QueryProtocol.parse("ui-input com.x --key back"))
        assertTrue(QueryProtocol.parse("ui-input com.x") is QueryRequest.Invalid) // ni text ni key
        assertNull(QueryProtocol.parse("ui-input com.x --key tab")) // tecla desconocida
        // 300 caracteres (lo que acepta inspector_input) aunque cada uno viaje como %XX%XX: ui-input tiene línea larga
        val acentos = "%C3%A1".repeat(300)
        assertEquals(QueryRequest.UiInput("com.x", null, "á".repeat(300), null), QueryProtocol.parse("ui-input com.x --text $acentos"))
        assertTrue("ui-input" in QueryProtocol.NEW_COMMANDS)
        assertNull(QueryProtocol.parse("ui-input com.x --text " + "a".repeat(301)))  // más de 300 caracteres
    }

    @Test fun uiSwipeParse() {
        // por nodo: dir + exactamente uno de view/id; frac por defecto 0.6, dur por defecto 300
        assertEquals(QueryRequest.UiSwipe("com.x", null, 3, "up", 0.6, 0, 0, 0, 0, 300), QueryProtocol.parse("ui-swipe com.x --id 3 --dir up"))
        assertEquals(QueryRequest.UiSwipe("com.x", "com.x:id/l", null, "down", 0.8, 0, 0, 0, 0, 500),
            QueryProtocol.parse("ui-swipe com.x --view com.x:id/l --dir down --frac 0.8 --dur 500"))
        // por coordenadas: from/to, dir null
        assertEquals(QueryRequest.UiSwipe("com.x", null, null, null, 0.0, 100, 1500, 100, 300, 400),
            QueryProtocol.parse("ui-swipe com.x --from 100,1500 --to 100,300 --dur 400"))
        assertTrue(QueryProtocol.parse("ui-swipe com.x") is QueryRequest.Invalid)                       // ni nodo ni coordenadas (falta dir)
        assertTrue(QueryProtocol.parse("ui-swipe com.x --dir up --from 1,2 --to 3,4") is QueryRequest.Invalid)  // los dos modos
        assertTrue(QueryProtocol.parse("ui-swipe com.x --dir up") is QueryRequest.Invalid)              // por nodo sin view/id
        assertTrue(QueryProtocol.parse("ui-swipe com.x --view a --id 1 --dir up") is QueryRequest.Invalid)      // view e id
        assertTrue(QueryProtocol.parse("ui-swipe com.x --from 1,2") is QueryRequest.Invalid)            // coordenadas incompletas
        assertNull(QueryProtocol.parse("ui-swipe com.x --id 1 --dir diagonal"))                         // dirección inválida
        assertNull(QueryProtocol.parse("ui-swipe com.x --id 1 --dir up --frac 2"))                      // frac fuera de 0.05..1
        assertTrue(QueryProtocol.parse("ui-swipe com.x --from 1,2,3 --to 4,5") is QueryRequest.Invalid)  // coordenada mal formada
    }

    @Test fun parsesNativeMemoryCommands() {
        assertEquals(QueryRequest.Modules("com.x"), QueryProtocol.parse("modules com.x"))
        assertEquals(QueryRequest.NativeRead("com.x", "libp.so+0x1a2c", 64), QueryProtocol.parse("native-read com.x libp.so+0x1a2c 64"))
        assertEquals(QueryRequest.NativeRead("com.x", "conscrypt/lib64/libp.so+0x10", 8), QueryProtocol.parse("native-read com.x conscrypt/lib64/libp.so+0x10 8"))  // ruta parcial
        assertEquals(QueryRequest.NativeRead("com.x", "0x7f001000", 1), QueryProtocol.parse("native-read com.x 0x7f001000 1"))
        assertNull(QueryProtocol.parse("native-read com.x 0x7f001000 0"))
        assertNull(QueryProtocol.parse("native-read com.x 0x7f001000 65537"))
        assertNull(QueryProtocol.parse("native-read com.x libp.so 8"))
        assertEquals(QueryRequest.NativeRead("com.x", "0x7f001000", 65536, b64 = true), QueryProtocol.parse("native-read com.x 0x7f001000 65536 --b64"))
        assertNull(QueryProtocol.parse("native-read com.x 0x7f001000 8 --hex"))
        assertEquals(QueryRequest.DexScan("com.x", false, 0, 0, 64), QueryProtocol.parse("dex-scan com.x"))
        assertEquals(QueryRequest.DexScan("com.x", true, 0x1000, 0x2000, 5), QueryProtocol.parse("dex-scan com.x --all --from 0x1000 --to 0x2000 --max 5"))
        assertNull(QueryProtocol.parse("dex-scan com.x --max 0"))
        assertNull(QueryProtocol.parse("dex-scan com.x --max 65"))
        assertNull(QueryProtocol.parse("dex-scan com.x --from zz"))
        assertNull(QueryProtocol.parse("dex-scan com.x --from 0x2000 --to 0x1000"))
        assertNull(QueryProtocol.parse("dex-scan com.x --to 0x0"))
        assertNull(QueryProtocol.parse("native-read com.x 0xzz 8"))
        assertEquals(QueryRequest.NativeFind("com.x", "deadbeef", null, 100), QueryProtocol.parse("native-find com.x 0xDEADBEEF"))
        assertEquals(QueryRequest.NativeFind("com.x", "6120", "libp.so", 5), QueryProtocol.parse("native-find com.x a%20 --text --module libp.so --max 5"))
        assertEquals(QueryRequest.NativeFind("com.x", "aa", null, 100, 0x1000L, 0x2000L, 0x1800L), QueryProtocol.parse("native-find com.x aa --from 0x1000 --to 0x2000 --after 0x1800"))
        assertNull(QueryProtocol.parse("native-find com.x aa --from zz"))
        assertNull(QueryProtocol.parse("native-find com.x aa --from 0x1000 --to 0x0"))  // to explícito 0 = sin tope en el agente
        assertNull(QueryProtocol.parse("native-find com.x aa --to 0x0"))
        assertNull(QueryProtocol.parse("native-find com.x aa --to 12"))  // sin 0x
        assertNull(QueryProtocol.parse("native-find com.x aa --from 0x2000 --to 0x1000"))  // to <= from
        assertTrue(QueryProtocol.parse("native-find com.x xyz") is QueryRequest.Invalid)
        assertNull(QueryProtocol.parse("native-find com.x aa --max x"))
        assertEquals(QueryRequest.NativeFind("com.x", "aa", "a/b/libp.so", 100), QueryProtocol.parse("native-find com.x aa --module a/b/libp.so"))  // ruta parcial válida
        assertNull(QueryProtocol.parse("native-find com.x aa --module lib*.so"))  // carácter inválido en el módulo
        assertNull(QueryProtocol.parse("modules com.x extra"))
    }

    @Test fun parsesNativeHookCommands() {
        assertEquals(QueryRequest.NativeHookList("com.x"), QueryProtocol.parse("native-hook com.x list"))
        assertEquals(QueryRequest.NativeHookClear("com.x", -1), QueryProtocol.parse("native-hook com.x clear all"))
        assertEquals(QueryRequest.NativeHookClear("com.x", 3), QueryProtocol.parse("native-hook com.x clear 3"))
        assertEquals(
            QueryRequest.NativeHookSet("com.x", "libcrypto.so", "0400001e", 1, ""),
            QueryProtocol.parse("native-hook com.x set libcrypto.so 0400001e"),
        )
        assertEquals(
            QueryRequest.NativeHookSet("com.x", "libcrypto.so", "0x7f10", 2, "x0:32,x1:16"),
            QueryProtocol.parse("native-hook com.x set libcrypto.so 0x7f10 --dump x0:32,x1:16 --max-hits 2"),
        )
        assertEquals(
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x1a2c", 1, ""),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x1a2c"),
        )
        assertEquals(
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x10", 1, "", hw = true),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --hw"),
        )
        assertEquals(  // registro alto con --hw (x8..x30/sp/pc): el PC debe aceptarlo
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x10", 1, "x24:32", hw = true),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --hw --dump x24:32"),
        )
        assertEquals(  // --all: engancha en todos los módulos que casen
            QueryRequest.NativeHookSet("com.x", "libcrypto.so", "SHA256_Update", 1, "x1:64,x2", all = true),
            QueryProtocol.parse("native-hook com.x set libcrypto.so SHA256_Update --dump x1:64,x2 --all"),
        )
        assertEquals(  // módulo por ruta parcial (con '/') para desambiguar dos del mismo nombre
            QueryRequest.NativeHookSet("com.x", "conscrypt/lib64/libcrypto.so", "SHA256_Update", 1, "x1:64,x2"),
            QueryProtocol.parse("native-hook com.x set conscrypt/lib64/libcrypto.so SHA256_Update --dump x1:64,x2"),
        )
        assertNull(QueryProtocol.parse("native-hook com.x set libfoo.so 00 --dump x31"))  // x31 no existe (usa sp)
        assertNull(QueryProtocol.parse("native-hook com.x clear 8"))     // ranura fuera de rango
        assertNull(QueryProtocol.parse("native-hook com.x set libfoo.so"))  // falta loc
        assertNull(QueryProtocol.parse("native-hook com.x set libfoo.so 0xzz"))  // loc inválida
        assertEquals(  // hook por nombre: símbolo exportado (desnudo si no es hex, o sym:NOMBRE)
            QueryRequest.NativeHookSet("com.x", "libcrypto.so", "SHA256_Init", 1, "x1:64"),
            QueryProtocol.parse("native-hook com.x set libcrypto.so SHA256_Init --dump x1:64"),
        )
        assertNotNull(QueryProtocol.parse("native-hook com.x set libc.so sym:face"))
        assertNotNull(QueryProtocol.parse("native-hook com.x set libfoo.so _ZN4bssl3FooEv"))
        assertNull(QueryProtocol.parse("native-hook com.x set libfoo.so sym:1abc"))  // un nombre no empieza por dígito
        assertNull(QueryProtocol.parse("native-hook com.x set libfoo.so a\$b"))
        assertNull(QueryProtocol.parse("native-hook com.x set libfoo.so 00 --dump y9"))  // dump inválido
        assertEquals(  // deref encadenado (Ronda 4): REG->+OFF[->+OFF]:bytes, hasta 4 saltos; el tope de bytes lo valida el agente
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x10", 1, "x2->+0xc10:256,x0:32,x1->+8->+0x20:8192", false),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump x2->+0xc10:256,x0:32,x1->+8->+0x20:8192"),
        )
        assertNotNull(QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump x0->+1->+2->+3->+4:16"))
        assertEquals(
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x10", 1, "x2=>+12:256,x3->+0x10=>+0:32", false),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump x2=>+12:256,x3->+0x10=>+0:32"),
        )
        assertEquals(  // offset base REG+OFF antes de la primera flecha: *(x0+0xc10); sin flechas, leer en REG+OFF
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x10", 1, "x0+0xc10->+0:256,x1+16:32,sp+8=>+12:4", false),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump x0+0xc10->+0:256,x1+16:32,sp+8=>+12:4"),
        )
        assertEquals(  // token `ret` = captura-en-retorno (el valor w0 al salir); SSL_read: x0,x1:N,ret
            QueryRequest.NativeHookSet("com.x", "libfoo.so", "+0x10", 1, "x0,x1:512,ret", false),
            QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump x0,x1:512,ret"),
        )
        for (bad in listOf("x0+0x10", "x0+0x10:0", "x0+:16", "x0+zz:16", "x0+0x10+8:16", "x0-0x10:8", "x0+0x10->+1->+2->+3->+4->+5:8", "ret:16", "xret"))
            assertNull(bad, QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump $bad"))
        for (bad in listOf("x2->+zz:256", "x0->:256", "x2->+0xc10", "x0->+1->+2->+3->+4->+5:16", "x0->+1:12345", "x0->+1:", "x0=>:16", "x0=>+1", "x0=>+1=>+2=>+3=>+4=>+5:16", "x0=+1:16", "x2->+8:0", "x2=>+8:0"))
            assertNull(bad, QueryProtocol.parse("native-hook com.x set libfoo.so +0x10 --dump $bad"))
        assertNull(QueryProtocol.parse("native-hook com.x bogus"))
    }

    // ---- memoria (fase 5) ----
    @Test fun parsesMemoryCommands() {
        assertEquals(QueryRequest.HeapHisto("com.x", 100), QueryProtocol.parse("heap-histo com.x"))
        assertEquals(QueryRequest.HeapHisto("com.x", 20), QueryProtocol.parse("heap-histo com.x --top 20"))
        assertEquals(QueryRequest.Heap("com.x", "com.x.Entrada", 200, false), QueryProtocol.parse("heap com.x com.x.Entrada"))
        assertEquals(QueryRequest.Heap("com.x", "com.x.A\$B", 5, true), QueryProtocol.parse("heap com.x com.x.A\$B --max 5 --sub"))
        assertEquals(QueryRequest.Object("com.x", 42, null, null, 0, 10), QueryProtocol.parse("object com.x 42 --field 0 --from 10"))
        assertEquals(QueryRequest.Referrers("com.x", 7), QueryProtocol.parse("referrers com.x 7"))
        assertEquals(QueryRequest.Alloc("com.x", 5, 16), QueryProtocol.parse("alloc com.x 5 --every 16"))
        assertNull(QueryProtocol.parse("heap com.x"))
        assertNull(QueryProtocol.parse("heap com.x A --max"))
        assertNull(QueryProtocol.parse("heap com.x A --max 1 --max 2"))
        assertNull(QueryProtocol.parse("heap com.x A --bogus"))
        assertNull(QueryProtocol.parse("referrers com.x 0"))
        assertNull(QueryProtocol.parse("referrers com.x -3"))
    }

    @Test fun classAtHashParsed() {
        assertEquals(QueryRequest.Object("com.x", null, "com.x.Token", 0x1a2b, null, 0), QueryProtocol.parse("object com.x com.x.Token@1a2b"))
        assertEquals(QueryRequest.Object("com.x", null, "com.x.Token", -1, null, 0), QueryProtocol.parse("object com.x com.x.Token@ffffffff"))
    }

    @Test fun badHashRejected() {
        assertNull(QueryProtocol.parse("object com.x com.x.Token@zz"))
        assertNull(QueryProtocol.parse("object com.x com.x.Token@"))
        assertNull(QueryProtocol.parse("object com.x com.x.Token@123456789"))
        assertNull(QueryProtocol.parse("object com.x @1a2b"))
    }

    @Test fun allocSecondsCappedAt60() {
        assertEquals(QueryRequest.Alloc("com.x", 60, 64), QueryProtocol.parse("alloc com.x 600"))
        assertNull(QueryProtocol.parse("alloc com.x 0"))
        assertNull(QueryProtocol.parse("alloc com.x abc"))
    }

    @Test fun parsesCapturePredicate() {
        assertEquals(QueryRequest.CapturePredicate("com.x", "[B", true, false, 0, 500), QueryProtocol.parse("capture com.x --returns [B --in-app"))
        assertEquals(QueryRequest.CapturePredicate("com.x", "Lc/a;", true, true, 5, 50), QueryProtocol.parse("capture com.x --returns Lc/a; --in-app --arm --from 5 --max 50"))
        assertTrue(QueryProtocol.parse("capture com.x --returns [B") is QueryRequest.Invalid)   // sin --in-app
        assertTrue(QueryProtocol.parse("capture com.x --in-app") is QueryRequest.Invalid)         // sin --returns
        assertTrue(QueryProtocol.parse("capture com.x --returns V --in-app") is QueryRequest.Invalid)  // V no es un retorno armable
        assertTrue(QueryProtocol.parse("capture com.x --returns Lc/a --in-app") is QueryRequest.Invalid)  // sin ';'
    }

    @Test fun parsesDeclares() {
        assertEquals(QueryRequest.Classes("com.x", null, null, true, 0, 200, null, "mkSumStrings"), QueryProtocol.parse("classes com.x --declares mkSumStrings --in-app"))
        assertEquals(QueryRequest.CapturePredicate("com.x", null, true, true, 0, 500, "lambda\$x\$0"), QueryProtocol.parse("capture com.x --declares lambda\$x\$0 --in-app --arm"))
        assertEquals(QueryRequest.CapturePredicate("com.x", null, true, false, 0, 500, "m"), QueryProtocol.parse("capture com.x --declares m --in-app"))
        assertTrue(QueryProtocol.parse("classes com.x --declares m --returns [B") is QueryRequest.Invalid)     // uno solo de los modos
        assertTrue(QueryProtocol.parse("classes com.x --declares a.b") is QueryRequest.Invalid)               // sin '.'
        assertTrue(QueryProtocol.parse("classes com.x --declares <init>") is QueryRequest.Invalid)
        assertTrue(QueryProtocol.parse("classes com.x --declares m;") is QueryRequest.Invalid)
        assertTrue(QueryProtocol.parse("capture com.x --declares m") is QueryRequest.Invalid)                 // exige --in-app
        assertTrue(QueryProtocol.parse("capture com.x --declares m --returns [B --in-app") is QueryRequest.Invalid)
        assertTrue(QueryProtocol.parse("capture com.x --declares <init> --in-app") is QueryRequest.Invalid)
    }

    @Test fun captureSetPermiteConstructores() {  // #3: hookear Clase.<init>/<clinit>
        assertEquals(QueryRequest.Capture("com.x", "com.x.Foo", "<init>", null, 3, true, true, true, null, false),
            QueryProtocol.parse("capture com.x com.x.Foo.<init>"))
        assertTrue(QueryProtocol.parse("capture com.x com.x.Foo.<clinit>") is QueryRequest.Capture)
        // --declares (predicado) sigue rechazando <init> por METHOD_NAME; solo el target Clase.método lo permite
        assertTrue(QueryProtocol.parse("capture com.x --declares <init> --in-app") is QueryRequest.Invalid)
    }

    @Test fun parsesStaticsAndCaptureCommands() {
        assertEquals(QueryRequest.Statics("com.x", "com.x.Config", null), QueryProtocol.parse("statics com.x com.x.Config"))
        assertEquals(QueryRequest.Statics("com.x", "com.x.Config", 2), QueryProtocol.parse("statics com.x com.x.Config --field 2"))
        assertEquals(
            QueryRequest.Capture("com.x", "com.x.Sesion", "iniciar", null, 3, true, true, true, null, false),
            QueryProtocol.parse("capture com.x com.x.Sesion.iniciar"),
        )
        assertEquals(
            QueryRequest.Capture("com.x", "com.x.S", "m", "(Ljava/lang/String;)V", 5, false, true, false, 20, true),
            QueryProtocol.parse("capture com.x com.x.S.m --sig %28Ljava%2Flang%2FString%3B%29V --depth 5 --no-this --no-ret --rate 20 --off"),
        )
        assertEquals(
            QueryRequest.Capture("com.x", "com.x.S", "m", null, 3, true, true, true, null, false, stack = false),
            QueryProtocol.parse("capture com.x com.x.S.m --no-stack"),
        )
        assertEquals(QueryRequest.Captures("com.x", null, null, null, 50, 0), QueryProtocol.parse("captures com.x"))
        assertEquals(
            QueryRequest.Captures("com.x", 3, "com.x.S.m", "tk-7f3a", 10, 0, 99),
            QueryProtocol.parse("captures com.x --session 3 --method com.x.S.m --text tk-7f3a --limit 10 --before 99"),
        )
        assertNull(QueryProtocol.parse("captures com.x --session 0"))
        assertEquals(QueryRequest.CaptureGet("com.x", 8, null), QueryProtocol.parse("capture-get com.x 8 --session live"))
        assertEquals(QueryRequest.CaptureGet("com.x", 8, 2), QueryProtocol.parse("capture-get com.x 8 --session 2"))
        assertNull(QueryProtocol.parse("capture-get com.x 0"))
        assertEquals(QueryRequest.CaptureOps("com.x", null, emptyList(), 0, 20, false), QueryProtocol.parse("capture-ops com.x"))
        assertEquals(
            QueryRequest.CaptureOps("com.x", 3, listOf("javax.crypto.Mac.doFinal", "a.B.c"), 7, 50, true),
            QueryProtocol.parse("capture-ops com.x --session 3 --method javax.crypto.Mac.doFinal,a.B.c --after 7 --limit 99 --bytes"),
        )
        assertNull(QueryProtocol.parse("capture-ops com.x --method a%20b"))
        assertNull(QueryProtocol.parse("capture-ops com.x --limit x"))
        assertEquals(
            QueryRequest.Call("com.x", "com.x.Firma.hmac", "[\"abc\"]", null, true, 5000, null, false, false, true),
            QueryProtocol.parse("call com.x com.x.Firma.hmac \"[\\\"abc\\\"]\" --on-main --observe"),
        )
    }

    @Test fun parsesFindValue() {
        assertEquals(QueryRequest.FindValue("com.x", null, "fx origen", false), QueryProtocol.parse("find-value com.x live fx%20origen"))
        assertEquals(QueryRequest.FindValue("com.x", 7, "fx-1", true), QueryProtocol.parse("find-value com.x 7 fx-1 --ci"))
        assertNull(QueryProtocol.parse("find-value com.x 0 fx-1"))
        assertNull(QueryProtocol.parse("find-value com.x live %zz"))
        assertNull(QueryProtocol.parse("find-value com.x live"))
    }

    @Test fun heapTextFlags() {
        assertEquals(QueryRequest.HeapText("com.x", "https://", false, false, 7, 100), QueryProtocol.parse("heap-text com.x https%3A%2F%2F"))
        assertEquals(QueryRequest.HeapText("com.x", "a b", true, false, 5, 20), QueryProtocol.parse("heap-text com.x a%20b --ci --in s,b --max 20"))
        assertEquals(QueryRequest.HeapText("com.x", "a", false, false, 7, 50, 1234), QueryProtocol.parse("heap-text com.x a --max 50 --after 1234"))
        assertTrue(QueryProtocol.parse("heap-text com.x a --after -1") !is QueryRequest.HeapText)
        assertEquals(QueryRequest.HeapText("com.x", "ñ", false, false, 7, 100), QueryProtocol.parse("heap-text com.x %C3%B1"))
        assertEquals(QueryRequest.HeapText("com.x", "6a7b", false, true, 7, 100), QueryProtocol.parse("heap-text com.x 6a7b --hex"))
        val bad = QueryProtocol.parse("heap-text com.x 6g --hex") as QueryRequest.Invalid
        assertTrue(bad.message.startsWith("Hex inválido"))
        assertNull(QueryProtocol.parse("heap-text com.x abc --in x"))
        assertNull(QueryProtocol.parse("heap-text com.x %ZZ"))
        assertNull(QueryProtocol.parse("heap-text com.x %0A"))
        assertNull(QueryProtocol.parse("heap-text com.x %FF"))
        assertEquals(QueryRequest.Invalid("Escribe qué buscar"), QueryProtocol.parse("heap-text com.x"))
    }

    @Test fun captureMethodSplit() {
        val r = QueryProtocol.parse("capture com.x com.x.Sesion.iniciar") as QueryRequest.Capture
        assertEquals("com.x.Sesion", r.cls)
        assertEquals("iniciar", r.method)
        assertNull(QueryProtocol.parse("capture com.x iniciar"))
    }

    @Test fun arrayClassNamesTravelPercentEncoded() {
        assertEquals(QueryRequest.Heap("com.x", "[I", 200, false), QueryProtocol.parse("heap com.x %5BI"))
        assertEquals(QueryRequest.Statics("com.x", "[Ljava/lang/String;", null), QueryProtocol.parse("statics com.x %5BLjava%2Flang%2FString%3B"))
        assertEquals(QueryRequest.Object("com.x", null, "[Ljava/lang/String;", 0x1a, null, 0), QueryProtocol.parse("object com.x %5BLjava%2Flang%2FString%3B@1a"))
        assertNull(QueryProtocol.parse("heap com.x %0A"))
        assertNull(QueryProtocol.parse("heap com.x %00"))
        assertNull(QueryProtocol.parse("heap com.x %C3%B1"))
        assertNull(QueryProtocol.parse("heap com.x [I"))
        assertNull(QueryProtocol.parse("heap com.x %5B"))
    }

    @Test fun controlCharsInTextRejected() {
        assertNull(QueryProtocol.parse("heap-text com.x a%00b"))
        assertNull(QueryProtocol.parse("heap-text com.x a%0Db"))
        assertNull(QueryProtocol.parse("captures com.x --text a%0Ab"))
    }

    @Test fun longPatternIsExplained() {
        assertEquals(QueryRequest.Invalid("Texto demasiado largo (máx. 128)"), QueryProtocol.parse("heap-text com.x " + "a".repeat(129)))
        assertEquals(QueryRequest.Invalid("Texto demasiado largo (máx. 128)"), QueryProtocol.parse("heap-text com.x " + "6a".repeat(65) + " --hex"))
        assertTrue(QueryProtocol.parse("heap-text com.x " + "a".repeat(128)) is QueryRequest.HeapText)
        assertNull(QueryProtocol.parse("heap-text com.x " + "a".repeat(301)))
    }

    @Test fun lineOver512IsNotParsedByServerReader() {
        // el tope de 512 lo aplica QueryServer (ver QueryServerTest.overlongLineGetsNoAnswerAndNeverReachesHandlers); aquí, el patrón máximo cabe
        val line = "heap-text com.x " + "%C3%B1".repeat(50) + " --in s,c,b --max 500"
        assertTrue(line.length < QueryProtocol.MAX_LINE)
        assertTrue(QueryProtocol.parse(line) is QueryRequest.HeapText)
    }

    @Test fun capturesPagingBefore() {
        assertEquals(QueryRequest.Captures("com.x", null, null, "tk", 200, 0, 50), QueryProtocol.parse("captures com.x --text tk --limit 999 --before 50"))
        assertNull(QueryProtocol.parse("captures com.x --text a --before 0"))
    }

    @Test fun capturesAfterAndBeforeAreNotInterchangeable() {
        assertEquals(QueryRequest.Captures("com.x", null, null, null, 50, 9), QueryProtocol.parse("captures com.x --after 9"))
        assertTrue((QueryProtocol.parse("captures com.x --before 9") as QueryRequest.Invalid).message.startsWith("--before solo se usa con --text"))
        assertTrue((QueryProtocol.parse("captures com.x --text a --after 9") as QueryRequest.Invalid).message.startsWith("--after no se combina"))
    }

    @Test fun parsesAllowCall() {
        assertEquals(QueryRequest.AllowCall("com.x", true), QueryProtocol.parse("allow-call com.x on"))
        assertEquals(QueryRequest.AllowCall("com.x", false), QueryProtocol.parse("allow-call com.x off"))
        assertNull(QueryProtocol.parse("allow-call com.x maybe"))
        assertNull(QueryProtocol.parse("allow-call ../x on"))
        assertEquals(QueryRequest.Apps, QueryProtocol.parse("apps"))
        assertNull(QueryProtocol.parse("apps com.x"))
    }

    @Test fun tokenizeNoQuotesEqualsSplit() {
        for (l in listOf("screen com.x", "heap com.x %5BLjava%2Flang%2FString%3B --max 3", "heap-text com.x a%20b --ci", "a  b", "mapping com.x 1.0%2B12%20beta 5"))
            assertEquals(l, l.split(' '), QueryProtocol.tokenize(l))
    }

    @Test fun sharedQuotingCases() {
        // mismo archivo que usa tools/inspector-cli/test/quote.test.js
        val f = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .map { java.io.File(it, "tools/inspector-cli/test/data/quoting.txt") }.first { it.isFile }
        val cases = f.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.map { it.split('\t') }
        assertTrue(cases.size >= 10)
        for ((arg, enc) in cases) assertEquals(arg, listOf("x", arg), QueryProtocol.tokenize("x $enc"))
        assertNull(QueryProtocol.tokenize("x \"abc"))
        assertNull(QueryProtocol.tokenize("x \"a\"b"))
        assertNull(QueryProtocol.tokenize("x \"a\\qb\""))  // otra barra: rechazada
        assertNull(QueryProtocol.tokenize("x \"abc\\"))    // barra final sin cierre
        assertEquals(listOf("x", ""), QueryProtocol.tokenize("x \"\""))
    }

    @Test fun lineLimit4096() {
        assertEquals(4096, QueryProtocol.MAX_LINE)
        assertEquals(QueryRequest.Apps, QueryProtocol.parse("apps"))
    }

    @Test fun parsesPinUnpinAndCallPin() {
        assertEquals(QueryRequest.Pin("com.x", 7, true), QueryProtocol.parse("pin com.x 7"))
        assertEquals(QueryRequest.Pin("com.x", 7, false), QueryProtocol.parse("unpin com.x 7"))
        assertEquals(QueryRequest.Pin("com.x", 0, false), QueryProtocol.parse("unpin com.x all"))
        assertNull(QueryProtocol.parse("pin com.x all"))
        assertNull(QueryProtocol.parse("pin com.x 0"))
        assertNull(QueryProtocol.parse("pin com.x"))
        assertEquals(QueryRequest.Call("com.x", "com.x.Calc.nueva", "[]", null, false, 5000, null, false, true),
            QueryProtocol.parse("call com.x com.x.Calc.nueva --pin"))
    }

    @Test fun parsesCallWithJsonArgs() {
        assertEquals(
            QueryRequest.Call("com.x", "com.x.Calc.sumar", "[2,3]", null, false, 5000, null),
            QueryProtocol.parse("call com.x com.x.Calc.sumar [2,3]"),
        )
        assertEquals(
            QueryRequest.Call("com.x", "com.x.Calc.dec", "[\"a b\",true]", "#12", true, 9000, "(Ljava/lang/String;Z)V"),
            QueryProtocol.parse("call com.x com.x.Calc.dec \"[\\\"a b\\\",true]\" --on #12 --on-main --timeout 9 --sig \"(Ljava/lang/String;Z)V\""),
        )
        assertEquals(QueryRequest.Call("com.x", "com.x.Calc.hora", "[]", "com.x.Tok@1a2b", false, 5000, null),
            QueryProtocol.parse("call com.x com.x.Calc.hora --on com.x.Tok@1a2b"))
        assertEquals(QueryRequest.Call("com.x", "com.x.Calc.nueva", "[]", null, false, 5000, null, true),
            QueryProtocol.parse("call com.x com.x.Calc.nueva --on-new"))
        assertNull(QueryProtocol.parse("call com.x Calc [1]"))
        assertNull(QueryProtocol.parse("call com.x com.x.Calc.m [1] --timeout 0"))
        assertNull(QueryProtocol.parse("call com.x com.x.Calc.m [1] --timeout 61"))
        assertNull(QueryProtocol.parse("call com.x com.x.Calc.m [1] --on nada"))
        assertNull(QueryProtocol.parse("call com.x com.x.Calc.m [1] --raro"))
        assertEquals(QueryRequest.Reconnect("com.x", 5848), QueryProtocol.parse("reconnect com.x 5848"))
        assertNull(QueryProtocol.parse("reconnect com.x 0"))
        assertNull(QueryProtocol.parse("reconnect com.x noentero"))
        assertEquals(QueryRequest.Get("com.x", "com.x.Config.MODO"), QueryProtocol.parse("get com.x com.x.Config.MODO"))
        assertEquals(QueryRequest.Get("com.x", "#12.valor.x"), QueryProtocol.parse("get com.x #12.valor.x"))
        assertNull(QueryProtocol.parse("get com.x a b"))
        assertEquals(QueryRequest.Methods("com.x", "com.x.Calc", true), QueryProtocol.parse("methods com.x com.x.Calc --inherited"))
    }

    @Test fun parsesTraceOptions() {
        assertEquals(QueryRequest.Trace("com.x", null, 0, 200, null, emptyList()), QueryProtocol.parse("trace com.x live"))
        assertEquals(
            QueryRequest.Trace("com.x", 4, 10, 2000, 500, listOf("com.a", "com.b.C")),
            QueryProtocol.parse("trace com.x 4 --after 10 --limit 99999 --since-ms 500 --include com.a --include com.b.C"),
        )
        assertNull(QueryProtocol.parse("trace com.x 0"))
        assertNull(QueryProtocol.parse("trace com.x live --after"))
        assertNull(QueryProtocol.parse("trace com.x live --after 1 --after 2"))
        assertEquals(QueryRequest.Events("com.x", null, "log", 5, 3), QueryProtocol.parse("events com.x live --category log --after 5 --limit 3"))
        assertEquals(QueryRequest.Net("com.x", 2, "hello", 100), QueryProtocol.parse("net com.x 2 --url hello"))
        assertEquals(QueryRequest.NetGet("com.x", null, 7, 8192), QueryProtocol.parse("net-get com.x live 7"))
        assertNull(QueryProtocol.parse("net-get com.x live 0"))
    }

    @Test fun parsesCaptureClear() {
        assertEquals(QueryRequest.CaptureClear("com.x"), QueryProtocol.parse("capture com.x --clear"))
        assertTrue(QueryProtocol.parse("capture com.x --clear com.x.S.m") is QueryRequest.Invalid)
        assertNull(QueryProtocol.parse("capture com.x com.x.S.m --clear"))
    }

    @Test fun parsesTraceMatch() {
        assertEquals(QueryRequest.Trace("com.x", null, 0, 200, null, emptyList(), "a.b", false), QueryProtocol.parse("trace com.x live --match a.b"))
        assertEquals(QueryRequest.Trace("com.x", null, 0, 200, null, emptyList(), "^a\\.b", true), QueryProtocol.parse("trace com.x live --match-re %5Ea%5C.b"))
        assertTrue(QueryProtocol.parse("trace com.x live --match a --match-re b") is QueryRequest.Invalid)
        assertNull(QueryProtocol.parse("trace com.x live --match " + "a".repeat(129)))
    }

    @Test fun profileAndJankParse() {
        assertEquals(QueryRequest.Profile("com.x", null, null, 20), QueryProtocol.parse("profile com.x live"))
        assertEquals(QueryRequest.Profile("com.x", 3, 9, 10), QueryProtocol.parse("profile com.x 3 --tid 9 --top 10"))
        assertEquals(QueryRequest.Profile("com.x", 3, null, 20, appOnly = true), QueryProtocol.parse("profile com.x 3 --app"))
        assertEquals(false, (QueryProtocol.parse("profile com.x 3") as QueryRequest.Profile).appOnly)
        assertEquals(QueryRequest.Jank("com.x", 3), QueryProtocol.parse("jank com.x 3"))
        assertEquals(null, QueryProtocol.parse("jank com.x 3 --top 1"))
        assertEquals(null, QueryProtocol.parse("profile com.x 0"))
    }

    @Test fun parsesBpSetWithOptions() {
        assertEquals(
            QueryRequest.Bp("com.x", "set", "com.x.A.tick", "(I)V", 12, true, true, 3, "arg0==1"),
            QueryProtocol.parse("bp com.x set com.x.A.tick --sig %28I%29V --line 12 --once --main --timeout 3 --if arg0%3D%3D1"),
        )
        assertEquals(QueryRequest.Bp("com.x", "set", "com.x.A.tick"), QueryProtocol.parse("bp com.x set com.x.A.tick"))
        // G3: --action force-return / set-local (valor en %XX)
        assertEquals(
            QueryRequest.Bp("com.x", "set", "com.x.A.tick", action = com.lordmacu.inspector.intervene.BpAction.ForceReturn(com.lordmacu.inspector.wire.InputValue.Z(false))),
            QueryProtocol.parse("bp com.x set com.x.A.tick --action force-return:false"),
        )
        assertEquals(
            QueryRequest.Bp("com.x", "set", "com.x.A.tick", action = com.lordmacu.inspector.intervene.BpAction.SetLocal(0, 3, com.lordmacu.inspector.wire.InputValue.Str("x"))),
            QueryProtocol.parse("bp com.x set com.x.A.tick --action set-local:3:%22x%22"),
        )
        assertNull(QueryProtocol.parse("bp com.x set com.x.A.tick --action bogus"))
        assertNull(QueryProtocol.parse("bp com.x set com.x.A.tick --action set-local:70000:1"))
        assertEquals(QueryRequest.Bp("com.x", "resume", id = -1, mode = 2), QueryProtocol.parse("bp com.x resume all over"))
        assertEquals(QueryRequest.Bp("com.x", "frame", id = 4, depth = 1), QueryProtocol.parse("bp com.x frame 4 1"))
        assertEquals(QueryRequest.Bp("com.x", "wait", timeoutS = 60), QueryProtocol.parse("bp com.x wait"))
        assertEquals(QueryRequest.Bp("com.x", "wait", timeoutS = 60), QueryProtocol.parse("bp com.x wait --timeout 900"))
        assertEquals(QueryRequest.Bp("com.x", "clear", id = 7), QueryProtocol.parse("bp com.x clear 7"))
        assertEquals(QueryRequest.Bp("com.x", "clear", id = -1), QueryProtocol.parse("bp com.x clear all"))
        assertEquals(QueryRequest.Bp("com.x", "hold", id = 4), QueryProtocol.parse("bp com.x hold 4"))
        assertEquals(QueryRequest.Bp("com.x", "hold", id = -1), QueryProtocol.parse("bp com.x hold all"))
        assertNull(QueryProtocol.parse("bp com.x hold"))
        assertNull(QueryProtocol.parse("bp com.x clear 0"))
        assertEquals(QueryRequest.Invalid("El slot debe estar entre 0 y 65535"), QueryProtocol.parse("bp com.x set-local 4 0 70000 1"))
        assertNull(QueryProtocol.parse("bp com.x set tick"))
        assertNull(QueryProtocol.parse("bp com.x set com.x.A.tick --line 0"))
        assertEquals(
            QueryRequest.Bp("com.x", "set-local", id = 4, depth = 0, slot = 2, value = com.lordmacu.inspector.wire.InputValue.Str("hi")),
            QueryProtocol.parse("bp com.x set-local 4 0 2 %22hi%22"),
        )
        assertEquals(
            QueryRequest.Bp("com.x", "force-return", id = 4, value = com.lordmacu.inspector.wire.InputValue.I(99)),
            QueryProtocol.parse("bp com.x force-return 4 99"),
        )
        assertNull(QueryProtocol.parse("bp com.x force-return all 99"))  // parkId debe ser > 0
        assertNull(QueryProtocol.parse("bp com.x force-return 4"))        // falta el valor
    }

    @Test fun parsesRuleReturnJsonValue() {
        assertEquals(
            QueryRequest.Rule("com.x", "return", "com.x.C.doble", null, 0, com.lordmacu.inspector.wire.InputValue.I(99)),
            QueryProtocol.parse("rule com.x return com.x.C.doble 99"),
        )
        assertEquals(
            QueryRequest.Rule("com.x", "arg", "com.x.C.f", "(I)I", 1, com.lordmacu.inspector.wire.InputValue.Str("mundo"), "", true),
            QueryProtocol.parse("rule com.x arg com.x.C.f 1 %22mundo%22 --sig %28I%29I --once"),
        )
        assertEquals(com.lordmacu.inspector.wire.InputValue.Handle(12), (QueryProtocol.parse("rule com.x return com.x.C.f %22%2312%22") as QueryRequest.Rule).value)
        assertEquals(com.lordmacu.inspector.wire.InputValue.Null, (QueryProtocol.parse("rule com.x return com.x.C.f null") as QueryRequest.Rule).value)
        assertTrue(QueryProtocol.parse("rule com.x return com.x.C.f abc") is QueryRequest.Invalid)
    }

    @Test fun parsesNetRuleWithBinaryBody() {
        val r = QueryProtocol.parse("net-rule com.x GET %2A/config --status 201 --header X-A%3A%20b --header X-B%3A%20c --body-len 5 --once")
        assertEquals(QueryRequest.NetRule("com.x", "add", "GET", "*/config", 201, listOf("X-A: b", "X-B: c"), null, 5, true), r)
        assertEquals(
            QueryRequest.NetRule("com.x", "add", "", "*/config", 200, emptyList(), "{\"modo\":\"pc\"}"),
            QueryProtocol.parse("net-rule com.x %2A %2A/config --body %7B%22modo%22%3A%22pc%22%7D"),
        )
        assertEquals(QueryRequest.NetRule("com.x", "clear", id = 3), QueryProtocol.parse("net-rule com.x clear 3"))
        assertNull(QueryProtocol.parse("net-rule com.x GET %2A/config --body a --body-len 5"))
        assertNull(QueryProtocol.parse("net-rule com.x GET %2A/config --body-len ${(1 shl 20) + 1}"))
        assertNull(QueryProtocol.parse("net-rule com.x GET %2A/config --status 99"))
        assertNull(QueryProtocol.parse("net-rule com.x get %2A/config"))
    }

    @Test fun parsesIvAllow() {
        assertEquals(QueryRequest.Iv("com.x", "allow", on = true), QueryProtocol.parse("iv com.x allow on"))
        assertEquals(QueryRequest.Iv("com.x", "allow", on = false), QueryProtocol.parse("iv com.x allow off"))
        assertNull(QueryProtocol.parse("iv com.x allow maybe"))
        assertEquals(QueryRequest.Iv("com.x", "status"), QueryProtocol.parse("iv com.x status"))
        assertEquals(QueryRequest.Iv("com.x", "undo-all"), QueryProtocol.parse("iv com.x undo-all"))
        assertEquals(QueryRequest.Iv("com.x", "log", 5L, 10, 20), QueryProtocol.parse("iv com.x log --session 5 --after 10 --limit 20"))
    }

    @Test fun rejectsUnknownSubcommand() {
        assertNull(QueryProtocol.parse("bp com.x bogus"))
        assertNull(QueryProtocol.parse("bp com.x"))
        assertNull(QueryProtocol.parse("rule com.x bogus"))
        assertNull(QueryProtocol.parse("iv com.x bogus"))
        assertNull(QueryProtocol.parse("net-rule com.x"))
    }

    @Test fun parsesTaps() {
        assertEquals(QueryRequest.Taps("com.x", null), QueryProtocol.parse("taps com.x live"))
        assertEquals(QueryRequest.Tap("com.x", 7, 0), QueryProtocol.parse("tap com.x 7 0"))
        assertNull(QueryProtocol.parse("tap com.x live -1"))
        assertNull(QueryProtocol.parse("tap com.x live"))
    }

    @Test fun stateParsing() {
        assertEquals(QueryRequest.State("com.x", null), QueryProtocol.parse("state com.x live"))
        assertEquals(QueryRequest.State("com.x", 7), QueryProtocol.parse("state com.x 7"))
        assertEquals(QueryRequest.StateList("com.x"), QueryProtocol.parse("state com.x list"))
        assertEquals(QueryRequest.StateAdd("com.x", "com.x.Sesion.token", true), QueryProtocol.parse("state com.x watch com.x.Sesion.token --initial"))
        assertEquals(QueryRequest.StateAdd("com.x", "com.x.A\$B.*", false), QueryProtocol.parse("state com.x watch com.x.A%24B.%2A"))
        assertEquals(QueryRequest.StateAdd("com.x", "com.x.A\$B.f", false), QueryProtocol.parse("state com.x watch com.x.A\$B.f"))
        assertEquals(QueryRequest.StateRemove("com.x", "com.x.Sesion.token"), QueryProtocol.parse("state com.x unwatch com.x.Sesion.token"))
        assertEquals(QueryRequest.StateFrameworks("com.x", true), QueryProtocol.parse("state com.x frameworks on"))
        assertEquals(QueryRequest.StateFrameworks("com.x", false), QueryProtocol.parse("state com.x frameworks off"))
        assertEquals(null, QueryProtocol.parse("state com.x frameworks"))
        assertEquals(null, QueryProtocol.parse("state com.x frameworks maybe"))
        assertEquals(QueryRequest.StateHistory("com.x", null, "com.x.Sesion.token", 12, 5, 10),
            QueryProtocol.parse("state-history com.x live com.x.Sesion.token --obj 12 --after 5 --limit 10"))
        assertEquals(QueryRequest.StateHistory("com.x", 3, "a.b", null, 0, 200), QueryProtocol.parse("state-history com.x 3 a.b"))
        assertEquals(QueryRequest.StateSearch("com.x", null, "tok-1", true, 3), QueryProtocol.parse("state-search com.x live tok%2D1 --ci --limit 3"))
        assertEquals(QueryRequest.StateSearch("com.x", null, "t", false, 50, 9), QueryProtocol.parse("state-search com.x live t --after 9"))
        // límites fuera de rango: se recortan, no fallan
        assertEquals(2000, (QueryProtocol.parse("state-history com.x live a.b --limit 99999") as QueryRequest.StateHistory).limit)
        assertNull(QueryProtocol.parse("state-history com.x live a.b --limit 0")); assertNull(QueryProtocol.parse("state-search com.x live t --limit 0"))
        assertTrue(listOf("state", "state-history", "state-search").all { it in QueryProtocol.NEW_COMMANDS })
        assertEquals(500, (QueryProtocol.parse("state-search com.x live t --limit 2000") as QueryRequest.StateSearch).limit)
        for (bad in listOf("state com.x", "state com.x watch", "state com.x watch a.b --x", "state-history com.x live",
            "state-search com.x live " + "a".repeat(129), "state-search com.x live"))
            assertNull(bad, QueryProtocol.parse(bad))
    }

    @Test fun readHandleParsing() {
        assertEquals(QueryRequest.ReadHandle("com.x", 5, 0, 4096, null), QueryProtocol.parse("read com.x 5"))
        assertEquals(QueryRequest.ReadHandle("com.x", 5, 10, 16384, "base64"), QueryProtocol.parse("read com.x 5 --offset 10 --len 16384 --enc base64"))
        assertEquals(QueryRequest.ReadHandle("com.x", 5, 0, 16384, null), QueryProtocol.parse("read com.x 5 --len 16385"))  // len se recorta a 16384
        assertEquals(QueryRequest.ReadHandle("com.x", 5, 0, 1, null), QueryProtocol.parse("read com.x 5 --len 0"))          // len se sube a 1
        assertNull(QueryProtocol.parse("read com.x 0"))                       // handle 0
        assertNull(QueryProtocol.parse("read com.x 5 --len -5"))              // len negativo
        assertNull(QueryProtocol.parse("read com.x 5 --enc latin1"))          // enc inválido
        assertNull(QueryProtocol.parse("read com.x 5 --offset -1"))           // offset negativo
    }

    @Test fun stateWatchNativeParsing() {
        assertEquals(QueryRequest.StateAddNative("com.x", "libx.so+0x10", 4, true, 0), QueryProtocol.parse("state com.x watch-native libx.so+0x10 4 --hw"))
        assertEquals(QueryRequest.StateAddNative("com.x", "libx.so+0x10", 64, false, 20), QueryProtocol.parse("state com.x watch-native libx.so+0x10 64 --poll 20"))
        assertEquals(QueryRequest.StateAddNative("com.x", "0x7f12", 8, false, 100), QueryProtocol.parse("state com.x watch-native 0x7f12 8"))
        assertNull(QueryProtocol.parse("state com.x watch-native libx.so+0x10 4 --hw --poll 20"))
        assertNull(QueryProtocol.parse("state com.x watch-native libx.so+0x10 4 --poll 10"))
        assertNull(QueryProtocol.parse("state com.x watch-native libx.so 4"))
        assertNull(QueryProtocol.parse("state com.x watch-native 0x7f12 0"))
    }
}
