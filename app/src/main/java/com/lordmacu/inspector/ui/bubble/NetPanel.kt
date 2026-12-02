package com.lordmacu.inspector.ui.bubble

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import com.lordmacu.inspector.wire.NativeLib
import com.lordmacu.inspector.net.RawChunk
import com.lordmacu.inspector.net.WsMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pestaña Red: lista de ítems decodificados (tocar copia, mantener/▸ abre el detalle). El feed vive en el BubbleController. */
@Composable
internal fun NetPanel(feed: NetFeed, hookDropped: Long = 0, nativeLibs: List<NativeLib> = emptyList(), onModify: ((NetEntry) -> Unit)? = null) {
    val entries by feed.entries.collectAsState()
    val follow by feed.follow.collectAsState()
    val showEnc by feed.showEncrypted.collectAsState()
    val detail by feed.detail.collectAsState()
    val listState = rememberLazyListState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var toast by remember { mutableStateOf<Toast?>(null) }
    // Instancia nueva en cada copia: el temporizador se reinicia aunque el texto sea idéntico.
    LaunchedEffect(toast) { if (toast != null) { delay(2500); toast = null } }
    // El texto (hasta ~200 000 caracteres) se arma fuera del hilo principal.
    fun copy(e: NetEntry, curl: Boolean) {
        scope.launch {
            val text = withContext(Dispatchers.Default) {
                runCatching { if (curl) NetFormat.exchangeAsCurl(e) else NetFormat.exchangeAsText(e) }
            }.getOrNull()
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val err = when {
                text == null || cm == null -> "No se pudo copiar"
                else -> runCatching { cm.setPrimaryClip(ClipData.newPlainText("App Inspector", text)) }.exceptionOrNull()
                    ?.let { if (it.isTooLarge()) "No se pudo copiar (demasiado grande)" else "No se pudo copiar" }
            }
            toast = Toast(err ?: ("Copiado" + (if (curl) " (cURL)" else "") + ": " + NetFormat.copyLabel(e)))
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
            NetDetail(d, onBack = { feed.detail.value = null }, onCopy = { curl -> copy(d, curl) }, onModify = onModify?.let { m -> { m(d) } })
        } else {
            NetList(feed, shown, listState, stopFollow, follow, showEnc, hidden, hookDropped, nativeLibs, onCopy = { copy(it, false) })
        }
        toast?.let {
            Surface(
                color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shape = RoundedCornerShape(6.dp), modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            ) {
                Text(it.text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }
    }
}

/** Aviso de red nativa: el tráfico de esas librerías no pasa por los ganchos Java. */
internal fun nativeWarning(libs: List<NativeLib>): String =
    "Esta app usa red nativa (" + libs.map { it.name }.distinct().joinToString(", ") +
        "): el tráfico de esas librerías no pasa por los ganchos Java, así que no lo verás aquí."

private class Toast(val text: String)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NetList(
    feed: NetFeed, shown: List<NetEntry>, listState: LazyListState, stopFollow: NestedScrollConnection,
    follow: Boolean, showEnc: Boolean, hidden: Int, hookDropped: Long, nativeLibs: List<NativeLib>, onCopy: (NetEntry) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        // Altura fija: que "Seguir" aparezca al tocar la lista no debe desplazar las filas.
        Row(Modifier.height(40.dp), verticalAlignment = Alignment.CenterVertically) {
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
        if (nativeLibs.isNotEmpty()) {
            Text(nativeWarning(nativeLibs), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
        }
        UnavailableHooksLine(feed.unavailable.collectAsState().value, feed.disabled.collectAsState().value)
        HorizontalDivider()
        if (shown.isEmpty()) {
            Text("Sin tráfico de red todavía.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        }
        // Al tocar la lista se deja de seguir: así la fila bajo el dedo no se mueve antes de soltar.
        val pauseFollow = Modifier.pointerInput(feed) {
            awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); feed.follow.value = false }
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds().then(pauseFollow).nestedScroll(stopFollow)) {
            items(shown, key = { it.id }) { e ->
                Row(
                    Modifier.fillMaxWidth()
                        .combinedClickable(
                            onClickLabel = "Copiar petición", onClick = { onCopy(e) },
                            onLongClickLabel = "Abrir detalle", onLongClick = { feed.detail.value = e },
                        )
                        .padding(start = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NetRow(e, Modifier.weight(1f).padding(vertical = 3.dp))
                    Box(
                        Modifier.size(48.dp).clickable(onClickLabel = "Abrir detalle") { feed.detail.value = e },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("▸", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { contentDescription = "Abrir detalle" })
                    }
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

internal enum class Tone { GREEN, BLUE, ORANGE, RED }

internal fun statusTone(status: Int) = when (status) {
    in 100..199, in 300..399 -> Tone.BLUE; in 200..299 -> Tone.GREEN; in 400..499 -> Tone.ORANGE; else -> Tone.RED
}

/** Colores de texto con contraste >= 4.5:1 sobre el tinte del chip: oscuros en tema claro, claros en tema oscuro. */
@Composable
private fun tone(t: Tone): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return when (t) {
        Tone.GREEN -> if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
        Tone.BLUE -> if (dark) Color(0xFF90CAF9) else Color(0xFF1565C0)
        Tone.ORANGE -> if (dark) Color(0xFFFFB74D) else Color(0xFFB45309)
        Tone.RED -> if (dark) Color(0xFFEF9A9A) else Color(0xFFC62828)
    }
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
                    if (e.ws) Chip("WS", tone(Tone.BLUE))
                    Chip(if (item.status > 0) item.status.toString() else "…", if (item.status > 0) tone(statusTone(item.status)) else gray)
                    if (item.protocol != "HTTP/1.1") Chip(item.protocol, gray)
                    val info = listOfNotNull(
                        item.respBody.size.takeIf { it > 0 }?.let { NetFormat.size(it) },
                        NetFormat.duration(item.startTs, item.endTs).takeIf { it.isNotEmpty() },
                    ).joinToString(" · ")
                    Text(info, fontSize = 10.sp, color = gray, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (e.cut || item.truncated) Chip("TRUNCADO", tone(Tone.ORANGE))
                    if (item.modified != null) Chip("modificada", tone(Tone.ORANGE))
                }
                item is WsMessage -> {
                    Chip("WS", tone(Tone.BLUE))
                    Text("${e.wsMessages.size} mensajes", fontSize = 10.sp, color = gray)
                }
                item is RawChunk -> {
                    Chip("crudo", gray)
                    Text((if (item.outgoing) "↑ " else "↓ ") + NetFormat.size(item.bytes.size), fontSize = 10.sp, color = gray)
                    if (e.cut) Chip("TRUNCADO", tone(Tone.ORANGE))
                }
            }
        }
        val (host, path) = NetFormat.hostAndPath(e)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(host, fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false), color = MaterialTheme.colorScheme.onSurface)
            if (path.isNotEmpty()) Text(NetFormat.midCut(path, 60), modifier = Modifier.weight(2f, fill = false), fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, color = gray)
        }
    }
}

/** TransactionTooLargeException (Binder) o OutOfMemoryError, también como causa. */
private fun Throwable.isTooLarge(): Boolean =
    generateSequence(this) { it.cause }.take(5).any { it is android.os.TransactionTooLargeException || it is OutOfMemoryError }
