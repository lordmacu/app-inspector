package com.lordmacu.fixture.mem

class Sesion {
    @JvmField var intentos: Int = 0

    /** Valor del próximo token; el burst lo cambia antes de cada llamada. */
    @JvmField var siguiente: String = "tk-7f3a"

    fun iniciar(usuario: Usuario): Token {
        val token = Token(siguiente, System.currentTimeMillis() + 1000)
        intentos++
        return token
    }
}
