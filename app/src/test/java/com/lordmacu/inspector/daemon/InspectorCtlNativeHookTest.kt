package com.lordmacu.inspector.daemon

import org.junit.Assert.assertEquals
import org.junit.Test

class InspectorCtlNativeHookTest {
    @Test fun `el --dump viaja codificado y se decodifica en la linea del socket`() {
        val enc = "x2%2D%3E%2B0xc10%3A256%2Cx0%3A32"
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x2->+0xc10:256,x0:32 --hw",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", enc, "--hw")),
        )
        // el dump viejo sin codificar sigue igual
        assertEquals(
            "native-hook com.x set libfoo.so +0x10 --dump x0:32",
            InspectorCtl.nativeHookLine(listOf("native-hook", "com.x", "set", "libfoo.so", "+0x10", "--dump", "x0:32")),
        )
    }
}
