package com.lordmacu.inspector.net

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/**
 * Adaptador gancho de red -> [NetChunk]. TODA la tabla de nombres vive aquí (un solo sitio) para que la Task 4
 * (ganchos del agente, spec §8a) la alinee con los nombres reales.
 *
 * Convención: categoría `net`; el nombre es `<capa>.<operación>` (p. ej. `tls.read`, `socket.write`,
 * `NativeCrypto.SSL_read`). La dirección sale de la operación (lectura = entrante, escritura = saliente); el valor
 * `BYTES` lleva los bytes. Una lectura solo cuenta en el retorno (fase 1) y una escritura solo en la entrada
 * (fase 0). `connId` = `objId`. Las capas con "tls", "ssl" o "conscrypt" en el nombre (o ops `ssl_*`) llevan bytes
 * en claro; las demás (socket/canal) pueden llevar bytes cifrados, que el NetState detecta por contenido.
 */
object HookToNetChunk {
    const val CATEGORY = "net"

    private val IN_OPS = setOf("read", "recv", "receive", "unwrap")
    private val OUT_OPS = setOf("write", "send", "wrap")

    /** [truncated]: el agente cortó este fragmento (o [origLen] > bytes); [layer]: primera parte del nombre. */
    class Mapped(
        val chunk: NetChunk, val truncated: Boolean, val origLen: Int, val layer: String, val datagram: Boolean,
    )

    private class Parsed(val layer: String, val incoming: Boolean, val tls: Boolean)

    private fun parse(name: String): Parsed? {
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
        val tls = sslOp || layer.contains("tls") || layer.contains("ssl") || layer.contains("conscrypt")
        return Parsed(layer, incoming, tls)
    }

    /** true si el gancho `net` tiene un nombre que el adaptador sabe interpretar. */
    fun recognizes(def: AgentMessage.HookDef): Boolean = def.category == CATEGORY && parse(def.name) != null

    /** null si no es un gancho de red reconocido, no es la fase útil o no trae bytes. */
    fun map(h: AgentMessage.Hook, def: AgentMessage.HookDef?): Mapped? {
        if (def == null || def.category != CATEGORY) return null
        val p = parse(def.name) ?: return null
        // Lectura: bytes en el retorno; escritura: en la entrada.
        if (h.phase != (if (p.incoming) 1 else 0)) return null
        val b = h.values.firstOrNull { it is WireValue.Bytes } as WireValue.Bytes? ?: return null
        if (b.data.isEmpty()) return null
        val truncated = b.truncated || b.totalLen > b.data.size
        val origLen = b.totalLen.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        return Mapped(
            NetChunk(
                connId = h.objId, outgoing = !p.incoming, bytes = b.data, ts = h.ts, tls = p.tls,
                truncated = truncated, origLen = origLen,
            ),
            truncated = truncated,
            origLen = origLen,
            layer = p.layer,
            datagram = p.layer.startsWith("udp") || p.layer.startsWith("datagram"),
        )
    }
}
