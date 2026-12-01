package com.lordmacu.inspector.ui.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.WsMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pestaña Red: lista de ítems decodificados (tocar copia, mantener/▸ abre el detalle). El feed vive en el BubbleController. */
@Composable
internal fun NetPanel(feed: NetFeed, hookDropped: Long = 0) {
    val entries by feed.entries.collectAsState()
    val follow by feed.follow.collectAsState()
    val showEnc by feed.showEncrypted.collectAsState()
    val detail by feed.detail.collectAsState()
    val listState = rememberLazyListState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2500); toast = null } }
    // El texto (hasta ~1 MiB) se arma fuera del hilo principal.
    fun copy(e: NetEntry, curl: Boolean) {
        scope.launch {
            val text = withContext(Dispatchers.Default) { if (curl) NetFormat.exchangeAsCurl(e) else NetFormat.exchangeAsText(e) }
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                ?.setPrimaryClip(ClipData.newPlainText("App Inspector", text))
            toast = "Copiado" + (if (curl) " (cURL)" else "") + ": " + NetFormat.copyLabel(e)
        }
    }

    // Mantiene el detalle abierto al día (p. ej. más mensajes WebSocket) sin recomponerlo si no cambió.
    LaunchedEffect(entries) {
        val d = feed.detail.value ?: return@LaunchedEffect
        entries.firstOrNull { it.id == d.id }?.let { if (it !== d) feed.detail.value = it }
    }
    val shown = remember(entries, showEnc) { if (showEnc) entries else entries.filter { !it.encrypted } }
    val hidden = remember(entries) { entries.count { it.encrypted } }
    LaunchedEffect(shown.size, shown.lastOrNull()?.id, follow, detail == null) {
        if (detail == null && follow && shown.isNotEmpty()) listState.scrollToItem(shown.lastIndex)
    }
    val stopFollow = remember(feed) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) feed.follow.value = false
                return Offset.Zero
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        val d = detail
        if (d != null) {
            NetDetail(d, onBack = { feed.detail.value = null }, onCopy = { curl -> copy(d, curl) })
        } else {
            NetList(feed, shown, listState, stopFollow, follow, showEnc, hidden, hookDropped, onCopy = { copy(it, false) })
        }
        toast?.let {
            Surface(
                color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shape = RoundedCornerShape(6.dp), modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            ) { Text(it, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NetList(
    feed: NetFeed, shown: List<NetEntry>, listState: LazyListState, stopFollow: NestedScrollConnection,
    follow: Boolean, showEnc: Boolean, hidden: Int, hookDropped: Long, onCopy: (NetEntry) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!follow) TextButton(onClick = { feed.follow.value = true }) { Text("Seguir") }
            if (hidden > 0 || showEnc) {
                TextButton(onClick = { feed.showEncrypted.value = !showEnc }) {
                    Text(if (showEnc) "Ocultar tráfico cifrado" else "Mostrar tráfico cifrado ($hidden)", fontSize = 12.sp)
                }
            }
        }
        if (hookDropped > 0) {
            // TODO(protocolo v3): contador de descartes solo de red (el agente ya tiene gNetDropped).
            Text("$hookDropped eventos de ganchos descartados (incluye los topes por segundo de logs, SQL, prefs y excepciones); si son de red, puede faltar tráfico.", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
        }
        UnavailableHooksLine(feed.unavailable.collectAsState().value, feed.disabled.collectAsState().value)
        HorizontalDivider()
        if (shown.isEmpty()) {
            Text("Sin tráfico de red todavía.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        }
        val sel = feed.detail.collectAsState().value?.id
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds().nestedScroll(stopFollow)) {
            items(shown, key = { it.id }) { e ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (e.id == sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .combinedClickable(onClick = { onCopy(e) }, onLongClick = { feed.detail.value = e })
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NetRow(e, Modifier.weight(1f))
                    Text("▸", fontSize = 16.sp, color = Color.Gray,
                        modifier = Modifier.clickable { feed.detail.value = e }.padding(horizontal = 8.dp, vertical = 4.dp))
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        }
        Text(
            "mostrando ${shown.size}" + if (follow) " · siguiendo" else "",
            fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 2.dp),
        )
    }
}

@Composable
private fun Chip(text: String, color: Color) = Text(
    text, fontSize = 10.sp, lineHeight = 12.sp, fontWeight = FontWeight.Bold, color = color, maxLines = 1,
    modifier = Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp, vertical = 1.dp),
)

private val GREEN = Color(0xFF2E7D32)
private val BLUE = Color(0xFF1565C0)
private val ORANGE = Color(0xFFEF6C00)
private val RED = Color(0xFFC62828)

internal fun statusColor(status: Int) = when (status) {
    in 100..199, in 300..399 -> BLUE; in 200..299 -> GREEN; in 400..499 -> ORANGE; else -> RED
}

/** Fila de dos líneas: candado/método/chips y destino + ruta. */
@Composable
private fun NetRow(e: NetEntry, modifier: Modifier) {
    val gray = MaterialTheme.colorScheme.onSurfaceVariant
    val item = e.item
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (e.tls) Text(NetFormat.LOCK, fontSize = 10.sp)
            when {
                e.encrypted -> {
                    Chip("cifrado", gray)
                    Text("↑ ${NetFormat.size(e.bytesOut.toInt())} ↓ ${NetFormat.size(e.bytesIn.toInt())}", fontSize = 10.sp, color = gray)
                }
                item is HttpExchange -> {
                    Text(item.method, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    if (e.ws) Chip("WS", BLUE)
                    Chip(if (item.status > 0) item.status.toString() else "…", if (item.status > 0) statusColor(item.status) else gray)
                    Chip(if (item.protocol == "h2") "h2" else item.protocol, gray)
                    val info = listOfNotNull(
                        item.respBody.size.takeIf { it > 0 }?.let { NetFormat.size(it) },
                        NetFormat.duration(item.startTs, item.endTs).takeIf { it.isNotEmpty() },
                    ).joinToString(" · ")
                    Text(info, fontSize = 10.sp, color = gray, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (e.cut || item.truncated) Chip("TRUNCADO", ORANGE)
                }
                item is WsMessage -> {
                    Chip("WS", BLUE)
                    Text("${e.wsMessages.size} mensajes", fontSize = 10.sp, color = gray)
                }
                item is RawChunk -> {
                    Chip("crudo", gray)
                    Text((if (item.outgoing) "↑ " else "↓ ") + NetFormat.size(item.bytes.size), fontSize = 10.sp, color = gray)
                    if (e.cut) Chip("TRUNCADO", ORANGE)
                }
            }
        }
        val (host, path) = NetFormat.hostAndPath(e)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(host, fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace, maxLines = 1, color = MaterialTheme.colorScheme.onSurface)
            if (path.isNotEmpty()) Text(NetFormat.midCut(path, 60), fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, color = gray)
        }
    }
}
