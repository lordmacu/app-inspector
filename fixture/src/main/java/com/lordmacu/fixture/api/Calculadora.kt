package com.lordmacu.fixture.api

object Calculadora {
    @JvmStatic fun sumar(a: Int, b: Int): Int = a + b
    @JvmStatic fun sumar(a: Long, b: Long): Long = a + b
    // Parámetro de tipo concreto (no Object): un handle de otro tipo debe fallar la verificación IsInstanceOf (status 8).
    @JvmStatic fun describir(c: Contador): String = "valor=" + c.valor
    // Arreglos literales como argumento: longitud y suma de los bytes (sin signo).
    @JvmStatic fun checksum(b: ByteArray): String = "n=" + b.size + " sum=" + b.sumOf { it.toInt() and 0xFF }
    @JvmStatic fun sumarInts(a: IntArray): Int = a.sum()
    @JvmStatic fun unir(s: Array<String>): String = s.joinToString("|")
}
