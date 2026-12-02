package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.net.Headers
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.WsMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun headersText(h: Headers): String =
    if (h.isEmpty()) "(sin cabeceras)" else h.joinToString("\n") { it.first + ": " + it.second }

private const val WS_SHOWN = 200

/** "modificada · regla #3 · original no leída" (regla 0 = no se supo cuál). */
internal fun ivBadge(m: com.lordmacu.inspector.intervene.IvMark): String =
    "modificada" + (if (m.ruleId > 0) " · regla #${m.ruleId}" else "") + " · original no leída"

/** Texto de la lista de mensajes WebSocket (últimos [WS_SHOWN], cada uno acotado). */
internal fun wsListText(msgs: List<WsMessage>): String {
    val shown = msgs.takeLast(WS_SHOWN)
    val head = if (msgs.size > shown.size) "… (${msgs.size - shown.size} mensajes anteriores)\n" else ""
    return head + shown.joinToString("\n") {
        (if (it.outgoing) "↑ " else "↓ ") + NetFormat.wsOpcode(it.opcode) + ": " + NetFormat.wsText(it).take(2048)
    }
}

/** Detalle de una fila de red. El formateo de cuerpos se hace fuera del hilo principal. */
@Composable
internal fun NetDetail(entry: NetEntry, onBack: () -> Unit, onCopy: (curl: Boolean) -> Unit = {}, onModify: (() -> Unit)? = null) {
    val item = entry.item
    var tab by remember(entry.id) { mutableStateOf(1) }
    // La lista de mensajes WebSocket se arma fuera del hilo principal.
    val wsMsgs = entry.wsMessages.ifEmpty { listOfNotNull(item as? WsMessage) }
    val wsText by produceState("", entry) {
        value = if (wsMsgs.isEmpty()) "" else withContext(Dispatchers.Default) { wsListText(wsMsgs) }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Volver") }
            TextButton(onClick = { onCopy(false) }) { Text("Copiar") }
            if (item is HttpExchange) TextButton(onClick = { onCopy(true) }) { Text("Copiar como cURL (bash)") }
            if (item is HttpExchange && onModify != null && !item.truncated && item.status > 0 && item.modified == null) {
                TextButton(onClick = onModify) { Text("Modificar esta respuesta") }
            }
            if (item is HttpExchange) {
                TextButton(onClick = { tab = 0 }, enabled = tab != 0) { Text("Petición") }
                TextButton(onClick = { tab = 1 }, enabled = tab != 1) { Text("Respuesta") }
            }
        }
        SelectionContainer {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(4.dp)) {
                when {
                    entry.encrypted -> {
                        mono(NetFormat.LOCK + " tráfico cifrado · " + NetFormat.target(entry))
                        mono("↑ ${NetFormat.size(entry.bytesOut.toInt())}  ↓ ${NetFormat.size(entry.bytesIn.toInt())}")
                        if (item is RawChunk) mono(NetFormat.hex(item.bytes, 256))
                    }
                    item is HttpExchange -> {
                        val body by produceState("Cargando…", entry, tab) {
                            value = withContext(Dispatchers.Default) {
                                if (tab == 0) NetFormat.bodyText(item.reqHeaders, item.reqBody, item.reqDecoded)
                                else NetFormat.bodyText(item.respHeaders, item.respBody, item.respDecoded)
                            }
                        }
                        item.modified?.let { mono(ivBadge(it)) }
                        mono((if (entry.tls) NetFormat.LOCK + " " else "") + (if (entry.ws) "[WS] " else "") +
                            item.method + " " + item.url + "  (" + item.protocol + ")")
                        if (tab == 0) {
                            mono("— Cabeceras —"); mono(headersText(item.reqHeaders))
                        } else {
                            mono("Estado ${item.status} · " + NetFormat.duration(item.startTs, item.endTs))
                            mono("— Cabeceras —"); mono(headersText(item.respHeaders))
                        }
                        mono("— Cuerpo —"); mono(body)
                        if (entry.cut) mono("(el flujo se cortó: el cuerpo puede estar incompleto)")
                        if (entry.wsMessages.isNotEmpty()) wsList(entry.wsMessages.size, wsText)
                    }
                    item is RawChunk -> {
                        val hex by produceState("Cargando…", entry) {
                            value = withContext(Dispatchers.Default) { NetFormat.hex(item.bytes) }
                        }
                        mono((if (entry.tls) NetFormat.LOCK + " " else "") + (if (item.outgoing) "↑ saliente " else "↓ entrante ") +
                            NetFormat.size(item.bytes.size) + " · " + NetFormat.target(entry))
                        mono(hex)
                    }
                    else -> wsList(wsMsgs.size, wsText)
                }
            }
        }
    }
}

@Composable
private fun mono(s: String) = Text(s, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)

@Composable
private fun wsList(count: Int, text: String) {
    mono("— Mensajes WebSocket ($count) —")
    mono(text)
}
