package com.lordmacu.fixture.mem

class Contacto(@JvmField val correo: String, @JvmField val firma: ByteArray) {
    companion object {
        @JvmField var ACTUAL: Contacto? = null
    }
}
