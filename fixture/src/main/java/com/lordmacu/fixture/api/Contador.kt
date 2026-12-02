package com.lordmacu.fixture.api

class Contador {
    @JvmField var valor: Int = 10
    fun incrementar(): Int = ++valor

    companion object {
        @JvmField val INSTANCIA = Contador()
    }
}
