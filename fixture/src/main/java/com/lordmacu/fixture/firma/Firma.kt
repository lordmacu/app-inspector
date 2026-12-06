package com.lordmacu.fixture.firma

import java.security.MessageDigest

/** e2e de capture diff (tanda 2 B): firmar(s) = hex(sha256(s)); se llama 3 veces con entradas distintas al arrancar. */
object Firma {
    fun firmar(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Tras unos segundos (el agente ya armo las capturas del launch), en un hilo propio. */
    fun alArrancar() {
        Thread({ Thread.sleep(4_000); listOf("uno", "dos", "tres").forEach { firmar(it) } }, "fx-firma").start()
    }
}
