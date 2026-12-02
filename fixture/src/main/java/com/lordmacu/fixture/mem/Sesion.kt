package com.lordmacu.fixture.mem

class Sesion {
    @JvmField var intentos: Int = 0

    fun iniciar(usuario: Usuario): Token {
        val token = Token("tk-7f3a", System.currentTimeMillis() + 1000)
        intentos++
        return token
    }
}
