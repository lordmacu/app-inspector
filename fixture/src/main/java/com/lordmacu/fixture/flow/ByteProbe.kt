package com.lordmacu.fixture.flow

import java.io.ByteArrayInputStream

// Para el e2e de ganchos: lecturas de ByteArrayInputStream con valores conocidos (gancho de framework de prueba).
object ByteProbe {
    fun run(): String {
        val src = ByteArrayInputStream("hola mundo".toByteArray())
        val buf = ByteArray(16)
        val n1 = src.read(buf, 0, 4) // "hola"
        try {
            src.read(null, 0, 1) // entra al metodo y sale por excepcion: no hay retorno
        } catch (e: NullPointerException) {
        }
        val buf2 = ByteArray(8)
        val n2 = src.read(buf2, 2, 6) // " mundo" en buf2[2..8)
        return "$n1:$n2"
    }
}
