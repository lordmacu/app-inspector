package com.lordmacu.inspector.net

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/** Fragmento de bytes crudos de una conexión (entrada del reensamblador). */
data class NetChunk(
    val connId: Long,
    val outgoing: Boolean,
    val bytes: ByteArray,
    val ts: Long,
    val tls: Boolean,
)

typealias Headers = List<Pair<String, String>>

fun Headers.header(name: String): String? =
    firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

sealed interface NetItem {
    val connId: Long
}

data class HttpExchange(
    override val connId: Long,
    val method: String,
    val url: String,
    val status: Int,
    val reqHeaders: Headers,
    val respHeaders: Headers,
    val reqBody: ByteArray,
    val respBody: ByteArray,
    val startTs: Long,
    val endTs: Long,
    val truncated: Boolean,
    val protocol: String = "HTTP/1.1",
    /** Representación legible de un cuerpo protobuf/gRPC (null si no aplica). */
    val reqDecoded: String? = null,
    val respDecoded: String? = null,
) : NetItem

data class WsMessage(
    override val connId: Long,
    val outgoing: Boolean,
    /** 1 texto, 2 binario, 8 cierre, 9 ping, 10 pong. */
    val opcode: Int,
    val text: String?,
    val bytes: ByteArray,
    val ts: Long,
) : NetItem

data class RawChunk(
    override val connId: Long,
    val outgoing: Boolean,
    val bytes: ByteArray,
    val ts: Long,
) : NetItem

data class Connection(val connId: Long, val protocol: String, val tls: Boolean, val firstTs: Long)

/** Buffer de bytes con consumo desde el frente. */
internal class Buf {
    private var a = ByteArray(256)
    private var s = 0
    private var e = 0
    val size get() = e - s
    operator fun get(i: Int): Byte = a[s + i]
    fun append(b: ByteArray) {
        if (e + b.size > a.size) {
            if (s > 0) { System.arraycopy(a, s, a, 0, e - s); e -= s; s = 0 }
            if (e + b.size > a.size) a = a.copyOf(maxOf(a.size * 2, e + b.size))
        }
        System.arraycopy(b, 0, a, e, b.size); e += b.size
    }
    fun take(n: Int): ByteArray { val r = a.copyOfRange(s, s + n); drop(n); return r }
    fun takeAll(): ByteArray = take(size)
    fun drop(n: Int) { s += n; if (s == e) { s = 0; e = 0 } }
    fun indexOf(pat: ByteArray, from: Int = 0): Int {
        var i = from
        while (i + pat.size <= size) {
            var ok = true
            for (j in pat.indices) if (a[s + i + j] != pat[j]) { ok = false; break }
            if (ok) return i
            i++
        }
        return -1
    }
    fun startsWith(p: ByteArray): Boolean {
        if (size < p.size) return false
        for (j in p.indices) if (a[s + j] != p[j]) return false
        return true
    }
}

internal object BodyCodec {
    /** Aplica Content-Encoding y, si es gRPC, decodifica el protobuf. */
    fun process(headers: Headers, raw: ByteArray): Pair<ByteArray, String?> {
        var body = raw
        val enc = headers.header("content-encoding")
        if (enc != null) {
            for (tok in enc.split(',').map { it.trim().lowercase() }.reversed()) {
                body = when (tok) {
                    "gzip", "x-gzip" -> gunzip(body) ?: body
                    "deflate" -> inflateAny(body) ?: body
                    else -> body
                }
            }
        }
        val ct = headers.header("content-type")?.lowercase() ?: ""
        val decoded = if (ct.startsWith("application/grpc")) {
            val gz = headers.header("grpc-encoding")?.lowercase() == "gzip"
            ProtobufRaw.renderGrpc(body, gz)
        } else null
        return body to decoded
    }

    fun gunzip(data: ByteArray): ByteArray? {
        if (data.size < 2 || data[0] != 0x1f.toByte() || data[1] != 0x8b.toByte()) return null
        val out = ByteArrayOutputStream()
        try {
            GZIPInputStream(data.inputStream()).use { zin ->
                val tmp = ByteArray(8192)
                while (true) { val n = zin.read(tmp); if (n < 0) break; out.write(tmp, 0, n) }
            }
        } catch (_: Exception) {
            // flujo truncado: nos quedamos con lo descomprimido hasta ahí
            if (out.size() == 0) return null
        }
        return out.toByteArray()
    }

    fun inflateAny(data: ByteArray): ByteArray? {
        for (nowrap in booleanArrayOf(false, true)) {
            val inf = Inflater(nowrap)
            try {
                val r = inflate(inf, data)
                if (r.isNotEmpty() || data.isEmpty()) return r
            } catch (_: Exception) {
            } finally { inf.end() }
        }
        return null
    }

    fun inflate(inf: Inflater, data: ByteArray): ByteArray {
        inf.setInput(data)
        val out = ByteArrayOutputStream()
        val tmp = ByteArray(8192)
        while (true) {
            val n = inf.inflate(tmp)
            if (n > 0) out.write(tmp, 0, n)
            else if (inf.finished() || inf.needsInput() || inf.needsDictionary()) break
        }
        return out.toByteArray()
    }
}
