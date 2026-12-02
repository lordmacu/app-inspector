package com.lordmacu.fixture.api

object Calculadora {
    @JvmStatic fun sumar(a: Int, b: Int): Int = a + b
    @JvmStatic fun sumar(a: Long, b: Long): Long = a + b
    // Parámetro de tipo concreto (no Object): un handle de otro tipo debe fallar la verificación IsInstanceOf (status 8).
    @JvmStatic fun describir(c: Contador): String = "valor=" + c.valor
}
