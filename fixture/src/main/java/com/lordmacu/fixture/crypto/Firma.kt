package com.lordmacu.fixture.crypto

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Firmador de prueba del escenario crypto-ops: HMAC-SHA256 con clave fija (2 updates + doFinal) y SHA-256 (digest). */
object Firma {
    val CLAVE = "fx-clave-hmac-2026".toByteArray()

    @JvmStatic fun hmac(msg: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(CLAVE, "HmacSHA256"))
        val b = msg.toByteArray()
        mac.update(b, 0, b.size / 2)
        mac.update(b, b.size / 2, b.size - b.size / 2)
        return mac.doFinal()
    }

    @JvmStatic fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
}
