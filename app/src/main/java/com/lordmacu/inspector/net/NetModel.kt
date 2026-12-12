package com.lordmacu.inspector.net

import com.lordmacu.inspector.intervene.IvMark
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
    /** El agente recortó el payload (p. ej. a 64 KiB): hay un hueco tras estos bytes. */
    val truncated: Boolean = false,
    val origLen: Int = bytes.size,
    /** Bytes que sirvió una regla de red de intervención (`net.iv.read`): la respuesta real nunca se leyó. */
    val served: Boolean = false,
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
    /** No es la respuesta real: la sirvió una regla de intervención. */
    val modified: IvMark? = null,
    /** Id del stream HTTP/2 (único en su conexión); 0 en HTTP/1.x. */
    val streamId: Int = 0,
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
    val truncated: Boolean = false,
) : NetItem

data class Connection(val connId: Long, val protocol: String, val tls: Boolean, val firstTs: Long)

internal object NetLimits {
    const val MAX_BODY = 8 shl 20
    const val MAX_HEAD = 64 shl 10
    const val MAX_WS_MESSAGE = 8 shl 20
    const val MAX_UNDECIDED = 256 shl 10
    const val MAX_H2_FRAME = 1 shl 20
    const val MAX_H2_FRAME_HARD = 16 shl 20
    const val MAX_STREAMS = 2048
}

/** Salida acotada: sigue contando lo que descarta (`overflow`). */
internal class CappedOut(private val cap: Int) {
    private var o = ByteArrayOutputStream()
    var overflow = false
        private set

    private var shed = false

    fun write(b: ByteArray, off: Int = 0, len: Int = b.size) {
        if (shed) return
        val room = cap - o.size()
        if (len <= room) o.write(b, off, len) else {
            if (room > 0) o.write(b, off, room)
            overflow = true
        }
    }

    // Stream nuevo: ByteArrayOutputStream.reset() conserva el array crecido (hasta el tope por conexión keep-alive).
    fun reset() { o = ByteArrayOutputStream(); overflow = false; shed = false }

    /** Suelta lo acumulado y deja de acumular (queda [overflow]): libera memoria sin romper al decodificador que lo usa. */
    fun shed() { o = ByteArrayOutputStream(); overflow = true; shed = true }
    val size get() = o.size()
    fun toByteArray(): ByteArray = o.toByteArray()
}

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
    fun peek(n: Int): ByteArray = a.copyOfRange(s, s + n)
    fun take(n: Int): ByteArray { val r = a.copyOfRange(s, s + n); drop(n); return r }
    fun takeAll(): ByteArray = take(size)
    fun drop(n: Int) { s += n; if (s == e) { s = 0; e = 0 } }
    fun indexOf(pat: ByteArray, from: Int = 0): Int {
        var i = maxOf(from, 0)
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

internal class Decomp(val bytes: ByteArray, val overflow: Boolean)

internal class Processed(val body: ByteArray, val decoded: String?, val truncated: Boolean)

internal object BodyCodec {
    /** Aplica Content-Encoding y, si es gRPC, decodifica el protobuf. */
    fun process(headers: Headers, raw: ByteArray): Processed {
        var body = raw
        var overflow = false
        val enc = headers.header("content-encoding")
        if (enc != null) {
            for (tok in enc.split(',').map { it.trim().lowercase() }.reversed()) {
                val r = when (tok) {
                    "gzip", "x-gzip" -> gunzip(body)
                    "deflate" -> inflateAny(body)
                    else -> null
                }
                if (r != null) { body = r.bytes; overflow = overflow || r.overflow }
            }
        }
        val ct = headers.header("content-type")?.lowercase() ?: ""
        val decoded = if (ct.startsWith("application/grpc")) {
            val gz = headers.header("grpc-encoding")?.lowercase() == "gzip"
            ProtobufRaw.renderGrpc(body, gz)
        } else null
        return Processed(body, decoded, overflow)
    }

    fun gunzip(data: ByteArray, limit: Int = NetLimits.MAX_BODY): Decomp? {
        if (data.size < 2 || data[0] != 0x1f.toByte() || data[1] != 0x8b.toByte()) return null
        val out = CappedOut(limit)
        try {
            GZIPInputStream(data.inputStream()).use { zin ->
                val tmp = ByteArray(8192)
                while (!out.overflow) {
                    val n = zin.read(tmp)
                    if (n < 0) break
                    out.write(tmp, 0, n)
                }
            }
        } catch (_: Exception) {
            // flujo truncado o corrupto: nos quedamos con lo descomprimido hasta ahí
        }
        val r = out.toByteArray()
        if (r.isEmpty()) return null
        return Decomp(r, out.overflow)
    }

    fun inflateAny(data: ByteArray, limit: Int = NetLimits.MAX_BODY): Decomp? {
        for (nowrap in booleanArrayOf(false, true)) {
            val inf = Inflater(nowrap)
            try {
                val r = inflate(inf, data, limit)
                if (r.bytes.isNotEmpty()) return r
            } catch (_: Exception) {
            } finally {
                inf.end()
            }
        }
        return null
    }

    /** Descomprime `data` con el Inflater dado, con tope de salida. */
    fun inflate(inf: Inflater, data: ByteArray, limit: Int = NetLimits.MAX_BODY): Decomp {
        inf.setInput(data)
        val out = CappedOut(limit)
        val tmp = ByteArray(8192)
        while (!out.overflow) {
            val n = inf.inflate(tmp)
            if (n > 0) out.write(tmp, 0, n) else break
        }
        return Decomp(out.toByteArray(), out.overflow)
    }
}
