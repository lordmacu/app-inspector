package com.lordmacu.inspector.net

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/**
 * Adaptador gancho de red -> [NetChunk]. TODA la tabla de nombres vive aquí (un solo sitio) para que la Task 4
 * (ganchos del agente, spec §8a) la alinee con los nombres reales.
 *
 * Convención: categoría `net`; el nombre es `<capa>.<operación>` (p. ej. `tls.read`, `socket.write`,
 * `NativeCrypto.SSL_read`). La dirección sale de la operación (lectura = entrante, escritura = saliente); el valor
 * `BYTES` lleva los bytes y se toma de la fase que lo traiga: el agente pone cada gancho de red con su BYTES en UNA sola
 * fase (lecturas en el retorno; escrituras byte[] en la entrada; escrituras ByteBuffer —NIO, `engine.wrap`— en el
 * retorno, con lo realmente consumido). `connId` = `objId`. Las capas con "tls", "ssl" o "conscrypt" en el nombre, la
 * capa `engine` (SSLEngine) y las ops `ssl_*` llevan bytes en claro; las demás (socket/canal) pueden llevar bytes
 * cifrados, que el NetState detecta por contenido. `net.conn` no es tráfico: lleva host/port/tls de la conexión
 * ([conn]).
 */
object HookToNetChunk {
    const val CATEGORY = "net"

    private val IN_OPS = setOf("read", "recv", "receive", "unwrap")
    private val OUT_OPS = setOf("write", "send", "wrap")
    const val CONN = "net.conn"
    /** HOOK sintético del agente: un trozo de respuesta falsa servido como lectura entrante (mismo `objId` que la conexión). */
    const val IV_READ = "net.iv.read"

    /** Destino de una conexión (HOOK `net.conn`: host STRING, port INT, tls BOOL). [host] vacío = desconocido. */
    class Conn(val connId: Long, val host: String, val port: Int, val tls: Boolean) {
        /** `host:port` (IPv6 entre corchetes); null si el agente no supo el host. */
        val label: String? get() = when {
            host.isEmpty() -> null
            port <= 0 -> host
            host.contains(':') -> "[$host]:$port"
            else -> "$host:$port"
        }
    }

    /** null si no es un `net.conn` bien formado. */
    fun conn(h: AgentMessage.Hook, def: AgentMessage.HookDef?): Conn? {
        if (def == null || def.category != CATEGORY || def.name != CONN) return null
        val host = (h.values.getOrNull(0) as? WireValue.Str)?.text ?: return null
        val port = (h.values.getOrNull(1) as? WireValue.IntV)?.v ?: -1
        val tls = (h.values.getOrNull(2) as? WireValue.BoolV)?.v ?: false
        return Conn(h.objId, host, port, tls)
    }

    /** [truncated]: el agente cortó este fragmento (o [origLen] > bytes); [layer]: primera parte del nombre. */
    class Mapped(
        val chunk: NetChunk, val truncated: Boolean, val origLen: Int, val layer: String, val datagram: Boolean,
    )

    private class Parsed(val layer: String, val incoming: Boolean, val tls: Boolean)

    private fun parse(name: String): Parsed? {
        if (name == IV_READ) return Parsed("net", true, false)  // el `tls` real sale de su net.conn (ver map)
        val lower = name.lowercase()
        val layer = lower.substringBefore('.')
        var op = lower.substringAfterLast('.').trim()
        val sslOp = op.startsWith("ssl_")
        if (sslOp) op = op.removePrefix("ssl_")
        val incoming = when (op) {
            in IN_OPS -> true
            in OUT_OPS -> false
            else -> return null
        }
        val tls = sslOp || layer.contains("tls") || layer.contains("ssl") || layer.contains("conscrypt") || layer == "engine"
        return Parsed(layer, incoming, tls)
    }

    /** true si el gancho `net` tiene un nombre que el adaptador sabe interpretar. */
    fun recognizes(def: AgentMessage.HookDef): Boolean =
        def.category == CATEGORY && (def.name == CONN || parse(def.name) != null)

    /** null si no es un gancho de red reconocido o no trae bytes (la fase no importa: cada gancho trae uno solo). */
    fun map(h: AgentMessage.Hook, def: AgentMessage.HookDef?, conn: Conn? = null): Mapped? {
        if (def == null || def.category != CATEGORY) return null
        val p = parse(def.name) ?: return null
        val b = h.values.firstOrNull { it is WireValue.Bytes } as WireValue.Bytes? ?: return null
        if (b.data.isEmpty()) return null
        val truncated = b.truncated || b.totalLen > b.data.size
        val origLen = b.totalLen.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val served = def.name == IV_READ
        return Mapped(
            NetChunk(
                connId = h.objId, outgoing = !p.incoming, bytes = b.data, ts = h.ts, tls = if (served) conn?.tls ?: false else p.tls,
                truncated = truncated, origLen = origLen, served = served,
            ),
            truncated = truncated,
            origLen = origLen,
            layer = p.layer,
            datagram = p.layer.startsWith("udp") || p.layer.startsWith("datagram"),
        )
    }
}
