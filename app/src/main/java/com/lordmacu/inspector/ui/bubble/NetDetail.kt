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

internal fun headersText(h: Headers): String =
    if (h.isEmpty()) "(sin cabeceras)" else h.joinToString("\n") { it.first + ": " + it.second }

/** Detalle de un ítem de red: Petición/Respuesta (HTTP), mensajes (WebSocket) o bytes en hex (crudo). */
@Composable
internal fun NetDetail(entry: NetEntry, wsMessages: List<WsMessage>, onBack: () -> Unit) {
    val item = entry.item
    var tab by remember(entry.id) { mutableStateOf(1) }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Volver") }
            if (item is HttpExchange) {
                TextButton(onClick = { tab = 0 }, enabled = tab != 0) { Text("Petición") }
                TextButton(onClick = { tab = 1 }, enabled = tab != 1) { Text("Respuesta") }
            }
        }
        SelectionContainer {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(4.dp)) {
                when (item) {
                    is HttpExchange -> {
                        val lock = if (entry.tls) "🔒 " else ""
                        mono(lock + item.method + " " + item.url + "  (" + item.protocol + ")")
                        if (tab == 0) {
                            mono("— Cabeceras —"); mono(headersText(item.reqHeaders))
                            mono("— Cuerpo —"); mono(NetFormat.bodyText(item.reqHeaders, item.reqBody, item.reqDecoded))
                        } else {
                            mono("Estado ${item.status} · " + NetFormat.duration(item.startTs, item.endTs))
                            mono("— Cabeceras —"); mono(headersText(item.respHeaders))
                            mono("— Cuerpo —"); mono(NetFormat.bodyText(item.respHeaders, item.respBody, item.respDecoded))
                        }
                        if (item.truncated) mono("(el flujo se cortó: el cuerpo puede estar incompleto)")
                        if (wsMessages.isNotEmpty()) wsList(wsMessages)
                    }
                    is WsMessage -> wsList(wsMessages.ifEmpty { listOf(item) })
                    is RawChunk -> {
                        mono((if (entry.tls) "🔒 " else "") + (if (item.outgoing) "↑ saliente " else "↓ entrante ") +
                            NetFormat.size(item.bytes.size) + " · " + NetFormat.target(item.connId))
                        mono(NetFormat.hex(item.bytes))
                    }
                }
            }
        }
    }
}

@Composable
private fun mono(s: String) = Text(s, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)

@Composable
private fun wsList(msgs: List<WsMessage>) {
    mono("— Mensajes WebSocket —")
    msgs.forEach { m ->
        mono((if (m.outgoing) "↑ " else "↓ ") + NetFormat.wsOpcode(m.opcode) + ": " + NetFormat.wsText(m))
    }
}
