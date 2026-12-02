package com.lordmacu.fixture.analisis

/** Cadena de 3 métodos: el valor viaja como arg0 de a -> b -> c. */
object Cadena {
    fun a(s: String): Int = b(s)
    fun b(s: String): Int = c(s)
    fun c(s: String): Int = s.length
    fun usar(s: String): Int = s.length
    fun extra(): Int = c("fx-extra-0001")
}
