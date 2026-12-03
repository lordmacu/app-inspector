package com.lordmacu.inspector.daemon

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkCertTest {
    private fun le(n: Long, bytes: Int) = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).also { if (bytes == 8) it.putLong(n) else it.putInt(n.toInt()) }.array()
    private fun lp(b: ByteArray) = le(b.size.toLong(), 4) + b
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Zip mínimo: relleno + [APK Signing Block con un par id→valor] + directorio central vacío + EOCD. */
    private fun apk(id: Int?, cert: ByteArray): File {
        val out = ByteArrayOutputStream()
        out.write("PADDING".toByteArray())
        if (id != null) {
            val signedData = lp(lp(ByteArray(0))) + lp(lp(cert))  // digests vacío + certificados [cert]
            val value = lp(lp(lp(signedData) + lp(ByteArray(0)) + lp(ByteArray(0))))  // signers[ signer(signedData, sigs, pubkey) ]
            val pair = le(4L + value.size, 8) + le(id.toLong(), 4) + value
            val size = pair.size + 8L + 16
            out.write(le(size, 8)); out.write(pair); out.write(le(size, 8)); out.write("APK Sig Block 42".toByteArray())
        }
        val cd = out.size()
        out.write(le(0x06054b50, 4)); out.write(ByteArray(12)); out.write(le(cd.toLong(), 4)); out.write(ByteArray(2))
        return File.createTempFile("apk", ".apk").also { it.deleteOnExit(); it.writeBytes(out.toByteArray()) }
    }

    private val cert = "certificado-der".toByteArray()

    @Test fun v2AndV3Match() {
        for (id in listOf(0x7109871a, 0xf05368c0.toInt())) {
            val f = apk(id, cert)
            assertEquals(sha(cert), ApkCert.certSha256(f))
            assertTrue(ApkCert.matches(f, sha(cert).uppercase()))
        }
    }

    @Test fun differentCertDoesNotMatch() {
        assertFalse(ApkCert.matches(apk(0x7109871a, cert), sha("otro".toByteArray())))
        assertFalse(ApkCert.matches(apk(0x7109871a, cert), ""))
    }

    @Test fun apkWithoutBlockOrGarbageIsRejected() {
        assertNull(ApkCert.certSha256(apk(null, cert)))
        assertNull(ApkCert.certSha256(apk(0x12345678, cert)))  // bloque sin v2/v3
        assertFalse(ApkCert.matches(File.createTempFile("junk", ".apk").also { it.writeBytes(ByteArray(100)) }, sha(cert)))
        assertFalse(ApkCert.matches(File("/no/existe.apk"), sha(cert)))
    }
}
