package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Pestaña Red: lista de ítems decodificados y, al tocar, su detalle. El feed vive en el BubbleController. */
@Composable
internal fun NetPanel(feed: NetFeed, hookDropped: Long = 0) {
    val entries by feed.entries.collectAsState()
    val follow by feed.follow.collectAsState()
    val showEnc by feed.showEncrypted.collectAsState()
    val detail by feed.detail.collectAsState()
    val unavailable by feed.unavailable.collectAsState()
    val disabled by feed.disabled.collectAsState()
    val listState = rememberLazyListState()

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

    val d = detail
    if (d != null) {
        NetDetail(d, onBack = { feed.detail.value = null })
        return
    }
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
        UnavailableHooksLine(unavailable, disabled)
        HorizontalDivider()
        if (shown.isEmpty()) {
            Text("Sin tráfico de red todavía.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds().nestedScroll(stopFollow)) {
            items(shown, key = { it.id }) { e ->
                Text(
                    NetFormat.entryLine(e),
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().clickable { feed.detail.value = e }.padding(vertical = 2.dp),
                )
            }
        }
        Text(
            "mostrando ${shown.size}" + if (follow) " · siguiendo" else "",
            fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 2.dp),
        )
    }
}
