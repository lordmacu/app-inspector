package com.lordmacu.inspector.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InspectorCtlNativeHookTest {
    @Test fun `el --dump viaja codificado y se decodifica en la linea del socket`() {
        val enc = "x2%2D%3E%2B0xc10%3A256%2Cx0%3A32"
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x2->+0xc10:256,x0:32 --hw",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", enc, "--hw")),
        )
        // '=' y '>' (=>) también viajan %XX
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x2=>+12:256",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", "x2%3D%3E%2B12%3A256")),
        )
        // offset base: x0+0xc10->+0:256 (ctl.ps1 codifica también el '+')
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x0+0xc10->+0:256",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", "x0%2B0xc10%2D%3E%2B0%3A256")),
        )
        // el dump viejo sin codificar sigue igual
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x0:32",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", "x0:32")),
        )
    }

    @Test fun `un dump que tras decodificar sale de la gramatica se rechaza y no se arma linea`() {
        for (bad in listOf("x0:8%20--hw", "x0:8%0Ax1", "x2-%3E%2Bzz%3A8", "x0%2B0x10"))
            assertThrows(bad, IllegalArgumentException::class.java) {
                InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", bad))
            }
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x1->+8->+0x20:64",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", "x1%2D%3E%2B8%2D%3E%2B0x20%3A64")),
        )
    }
}
