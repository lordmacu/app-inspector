package com.lordmacu.inspector.net

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/**
 * Adaptador gancho de red -> [NetChunk]. TODA la tabla de nombres vive aquí (un solo sitio) para que la Task 4
 * (ganchos del agente, spec §8a) la alinee con los nombres reales.
 *
 * Convención: categoría `net`; el nombre es `<capa>.<operación>` (p. ej. `tls.read`, `socket.write`).
 * La dirección sale de la operación (lectura = entrante, escritura = saliente); el valor `BYTES` lleva los
 * bytes. Para no contar dos veces, una lectura solo cuenta en el retorno (fase 1, ya trae los bytes leídos) y una
 * escritura solo en la entrada (fase 0, lo que se va a enviar). `connId` = `objId` del gancho.
 */
object HookToNetChunk {
    const val CATEGORY = "net"

    /** Capas cuyos bytes viajan en claro dentro de TLS (Conscrypt, SSLEngine). */
    private val TLS_LAYERS = setOf("tls", "ssl", "conscrypt", "sslengine")

    /** Operaciones entrantes (el resto con [OUT_OPS] son salientes). */
    private val IN_OPS = setOf("read", "recv", "receive", "unwrap")
    private val OUT_OPS = setOf("write", "send", "wrap")

    class Mapped(val chunk: NetChunk, val truncated: Boolean, val origLen: Int)

    fun isNet(def: AgentMessage.HookDef?) = def?.category == CATEGORY

    /** null si no es un gancho de red reconocido, no es la fase útil o no trae bytes. */
    fun map(h: AgentMessage.Hook, def: AgentMessage.HookDef?): Mapped? {
        if (def == null || def.category != CATEGORY) return null
        val lower = def.name.lowercase()
        val layer = lower.substringBefore('.')
        val op = lower.substringAfter('.', lower).substringBefore('.').trim()
        val incoming = when (op) {
            in IN_OPS -> true
            in OUT_OPS -> false
            else -> return null
        }
        // Lectura: bytes en el retorno; escritura: en la entrada.
        if (h.phase != (if (incoming) 1 else 0)) return null
        val b = h.values.firstOrNull { it is WireValue.Bytes } as WireValue.Bytes? ?: return null
        if (b.data.isEmpty()) return null
        val tls = layer in TLS_LAYERS
        return Mapped(
            NetChunk(connId = h.objId, outgoing = !incoming, bytes = b.data, ts = h.ts, tls = tls),
            truncated = b.truncated || b.totalLen > b.data.size,
            origLen = b.totalLen,
        )
    }
}
