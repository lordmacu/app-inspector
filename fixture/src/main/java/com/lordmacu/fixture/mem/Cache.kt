package com.lordmacu.fixture.mem

class Cache private constructor() {
    @JvmField val entradas: ArrayList<Entrada> = ArrayList()

    companion object {
        @JvmField val INSTANCIA = Cache()
    }
}
