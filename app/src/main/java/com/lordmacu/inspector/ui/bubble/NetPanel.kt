package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Pestaña Red: lista de ítems decodificados y, al tocar, su detalle. */
@Composable
fun NetPanel(ctrl: BubbleController, pkg: String, sessionId: Long) {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val feed = remember(store, sessionId) { NetFeed(store, sessionId) }
    LaunchedEffect(feed) { feed.run() }
    val entries by feed.entries.collectAsState()
    var detail by remember(feed) { mutableStateOf<NetEntry?>(null) }
    val listState = rememberLazyListState()
    var follow by remember(feed) { mutableStateOf(true) }

    LaunchedEffect(entries.size, entries.lastOrNull()?.id, follow, detail) {
        if (detail == null && follow && entries.isNotEmpty()) listState.scrollToItem(entries.lastIndex)
    }

    val d = detail
    if (d != null) {
        NetDetail(d, feed.wsMessages(d.item.connId), onBack = { detail = null })
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (entries.isEmpty()) {
            Text("Sin tráfico de red todavía.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(entries, key = { it.id }) { e ->
                Text(
                    NetFormat.netLine(e.item, e.tls, feed.isWs(e.item.connId)),
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().clickable { follow = false; detail = e }.padding(vertical = 2.dp),
                )
            }
        }
        Text(
            "mostrando ${entries.size}" + if (follow) " · siguiendo" else "",
            fontSize = 11.sp, color = Color.Gray,
            modifier = Modifier.padding(vertical = 2.dp).clickable { follow = true },
        )
    }
}
