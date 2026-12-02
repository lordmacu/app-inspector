package com.lordmacu.inspector.api

import com.lordmacu.inspector.net.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiJsonTest {
    private fun ex(resp: ByteArray, headers: List<Pair<String, String>> = listOf("Content-Type" to "text/plain")) = HttpExchange(
        1, "GET", "https://127.0.0.1/hello", 200, listOf("Accept" to "*/*"), headers, ByteArray(0), resp, 1_000_000_000L, 1_012_000_000L, false,
    )

    @Test fun traceRowShape() {
        val j = ApiJson.traceRow(7, 100, 2, "main", "enter", 1, "com.x.A.m", listOf("1", "\"hola\""), null, false)
        assertEquals(
            "{\"seq\":7,\"ts\":100,\"tid\":2,\"thread\":\"main\",\"kind\":\"enter\",\"depth\":1,\"method\":\"com.x.A.m\"," +
                "\"args\":[\"1\",\"\\\"hola\\\"\"],\"ret\":null,\"threw\":false}",
            j,
        )
        val exit = ApiJson.traceRow(8, 101, 2, "main", "exit", 1, "com.x.A.m", null, "x".repeat(600), true)
        assertTrue(exit.contains("\"threw\":true") && exit.contains("\"cut\":true"))
        assertTrue(exit.length < 800)
        assertEquals("{\"events\":[a,b],\"next\":9,\"truncated\":true}", ApiJson.trace(listOf("a", "b"), 9, true))
    }

    @Test fun netGetBodyCapped() {
        val big = ApiJson.netGet(3, ex("z".repeat(20_000).toByteArray()))
        assertTrue(big.contains("\"truncated\":true"))
        assertTrue(big.contains("\"bodyBytes\":20000"))
        assertTrue("el cuerpo va recortado a 8 KB", big.length < 10_000)
        val small = ApiJson.netGet(3, ex("hola".toByteArray()))
        assertTrue(small.contains("\"body\":\"hola\"") && small.contains("\"truncated\":false"))
        assertTrue(small.contains("\"ms\":12.0"))
        // binario: base64
        val bin = ApiJson.netGet(3, ex(byteArrayOf(0, 1, 2, 3)))
        assertTrue(bin.contains("\"encoding\":\"base64\"") && bin.contains("AAECAw=="))
        // tope pedido
        assertTrue(ApiJson.netGet(3, ex("0123456789".toByteArray()), 4).contains("\"body\":\"0123\""))
    }

    @Test fun netRowShape() {
        val j = ApiJson.netRow(5, ex("hola".toByteArray()))
        assertTrue(j, j.startsWith("{\"id\":5,\"method\":\"GET\",\"url\":\"https://127.0.0.1/hello\",\"status\":200"))
        assertTrue(j, j.contains("\"respBytes\":4") && j.contains("\"modified\":false"))
    }

    @Test fun methodsCappedAndRealSig() {
        val c = Candidate("La/a;", "a", "(La/b;)V", false, "calc")
        val j = ApiJson.methods(List(600) { c }) { it.replace("La/b;", "Lcom/x/B;") }
        assertTrue(j.endsWith("\"truncated\":true}"))
        assertEquals(500, Regex("\"real\":").findAll(j).count())
        assertTrue(j.contains("(Lcom/x/B;)V"))
    }
}
