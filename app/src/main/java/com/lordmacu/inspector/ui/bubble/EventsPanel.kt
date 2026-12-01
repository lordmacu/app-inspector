package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.store.HookRow

internal fun categoryColor(cat: String): Color = when (cat) {
    "exception" -> Color(0xFFE53935)
    "prefs" -> Color(0xFF7CB342)
    "sql" -> Color(0xFF29B6F6)
    "log" -> Color(0xFF9E9E9E)
    "intent" -> Color(0xFFFFA726)
    "crypto" -> Color(0xFFAB47BC)
    "dexload" -> Color(0xFF26A69A)
    else -> Color(0xFF78909C)
}

/** Pestaña Eventos: lista con chip de categoría, filtro por categoría y detalle al tocar. */
@Composable
fun EventsPanel(ctrl: BubbleController, pkg: String, sessionId: Long) {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val feed = remember(store, sessionId) { EventsFeed(store, sessionId) }
    LaunchedEffect(feed) { feed.run() }

    val rows by feed.rows.collectAsState()
    val defs by feed.defs.collectAsState()
    val threads by feed.threads.collectAsState()
    val category by feed.category.collectAsState()
    val follow by feed.follow.collectAsState()
    var detail by remember(feed) { mutableStateOf<HookRow?>(null) }
    val listState = rememberLazyListState()

    val categories = remember(defs) {
        defs.values.map { it.category }.filter { it != HookToNetChunk.CATEGORY }.distinct().sorted()
    }
    LaunchedEffect(rows.size, rows.lastOrNull()?.seq, follow) {
        if (follow && rows.isNotEmpty()) listState.scrollToItem(rows.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = category == null, onClick = { feed.category.value = null }, label = { Text("Todos", fontSize = 11.sp) })
            categories.forEach { c ->
                FilterChip(
                    selected = category == c, onClick = { feed.category.value = c },
                    label = { Text(c, fontSize = 11.sp) }, modifier = Modifier.padding(start = 4.dp),
                )
            }
            TextButton(onClick = { feed.follow.value = !follow }) { Text(if (follow) "Pausar lista" else "Seguir") }
        }
        if (rows.isEmpty()) {
            Text("Sin eventos todavía.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(rows, key = { it.seq }) { row ->
                val cat = defs[row.hook.hookId]?.category ?: "?"
                Row(
                    Modifier.fillMaxWidth().clickable { detail = row }.padding(vertical = 1.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        cat, fontSize = 9.sp, color = Color.White,
                        modifier = Modifier
                            .background(categoryColor(cat), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                    Text(
                        " " + NetFormat.eventLine(row.hook, defs),
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (cat == "exception") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        detail?.let { d ->
            Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).background(Color(0x22FFFFFF)).padding(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Detalle del evento", fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { detail = null }) { Text("Cerrar") }
                }
                SelectionContainer {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        NetFormat.eventDetail(d, defs, threads).forEach {
                            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)
                        }
                    }
                }
            }
        }
        Text("mostrando ${rows.size}" + if (follow) " · siguiendo" else "", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 2.dp))
    }
}
