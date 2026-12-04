package com.lordmacu.inspector.daemon

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * Huella del certificado de firma de un APK, leída del APK Signing Block (v3, si no v2) sin dependencias. NO valida la
 * firma criptográfica: se usa sobre una copia de un APK que PackageManager ya validó al instalarlo (ver service.sh).
 */
object ApkCert {
    private const val ID_V2 = 0x7109871a
    private const val ID_V3 = 0xf05368c0.toInt()
    private const val ID_V31 = 0x1b93ad61
    private val MAGIC = "APK Sig Block 42".toByteArray()
    private const val MAX_BLOCK = 16L * 1024 * 1024

    /** Huella del bloque preferido (v3.1 > v3 > v2), para mensajes; null si no hay bloque o no se parsea. */
    fun certSha256(apk: File): String? = allCerts(apk)?.firstOrNull()

    /** Huellas de TODOS los bloques presentes en orden v3.1, v3, v2; un bloque ilegible aparece como "" (nunca coincide). null: sin bloque de firma. */
    private fun allCerts(apk: File): List<String>? = try { RandomAccessFile(apk, "r").use { allCerts(it) } } catch (_: Exception) { null }

    private fun allCerts(f: RandomAccessFile): List<String>? {
        val len = f.length()
        val tailLen = minOf(len, 65_557L).toInt()
        val tail = ByteArray(tailLen).also { f.seek(len - tailLen); f.readFully(it) }
        var e = tailLen - 22
        while (e >= 0 && le(tail, e, 4) != 0x06054b50L) e--
        if (e < 0) return null
        val cd = le(tail, e + 16, 4)
        if (cd < 32 || cd > len) return null
        val foot = ByteArray(24).also { f.seek(cd - 24); f.readFully(it) }
        if (!foot.copyOfRange(8, 24).contentEquals(MAGIC)) return null
        val size = le(foot, 0, 8)  // bytes del bloque sin el primer campo de tamaño
        if (size < 24 || size > MAX_BLOCK || cd - size - 8 < 0) return null
        val block = ByteArray((size - 24).toInt()).also { f.seek(cd - size); f.readFully(it) }  // pares id-valor
        val pairs = HashMap<Int, ByteBuffer>()
        val b = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        while (b.remaining() >= 12) {
            val n = b.long
            if (n < 4 || n - 4 > b.remaining() - 4) return null
            val id = b.int
            pairs[id] = slice(b, (n - 4).toInt())
        }
        val present = listOf(ID_V31, ID_V3, ID_V2).mapNotNull { pairs[it] }
        if (present.isEmpty()) return null
        // Android puede verificar cualquiera (p. ej. v3.1 en 13+): hay que exigir la huella en todos los presentes.
        return present.map { firstCertSha(it) ?: "" }
    }

    private fun firstCertSha(v: ByteBuffer): String? {
        val signers = lp(v) ?: return null
        val signer = lp(signers) ?: return null          // primer firmante
        val signed = lp(signer) ?: return null           // signed data
        lp(signed) ?: return null                         // digests
        val certs = lp(signed) ?: return null
        val cert = lp(certs) ?: return null              // primer certificado X.509 DER
        return MessageDigest.getInstance("SHA-256").digest(ByteArray(cert.remaining()).also { cert.get(it) })
            .joinToString("") { "%02x".format(it) }
    }

    private fun le(a: ByteArray, o: Int, n: Int): Long { var r = 0L; for (i in n - 1 downTo 0) r = r shl 8 or (a[o + i].toLong() and 0xff); return r }

    private fun slice(b: ByteBuffer, n: Int): ByteBuffer {
        val s = b.slice().order(ByteOrder.LITTLE_ENDIAN); s.limit(n); b.position(b.position() + n); return s
    }

    /** Campo con prefijo de longitud u32 LE; avanza [b]. */
    private fun lp(b: ByteBuffer): ByteBuffer? {
        if (b.remaining() < 4) return null
        val n = b.int
        return if (n < 0 || n > b.remaining()) null else slice(b, n)
    }

    /** exit 0 si hay algún bloque y TODOS los presentes (v2/v3/v3.1) dan la huella [expected] (hex, sin distinguir mayúsculas), 1 si no. */
    fun matches(apk: File, expected: String): Boolean =
        expected.isNotBlank() && allCerts(apk).let { l -> l != null && l.all { it.equals(expected.trim(), ignoreCase = true) } }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size != 2) { System.err.println("uso: ApkCert <apk> <sha256>"); exitProcess(1) }
        val ok = matches(File(args[0]), args[1])
        System.err.println(if (ok) "firma ok" else "firma NO coincide: ${certSha256(File(args[0]))}")
        exitProcess(if (ok) 0 else 1)
    }
}
