package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.ui.NameResolver

internal fun categoryColor(cat: String): Color = when (cat) {
    "exception" -> Color(0xFFE53935)
    "prefs" -> Color(0xFF7CB342)
    "sql" -> Color(0xFF29B6F6)
    "log" -> Color(0xFF9E9E9E)
    "intent" -> Color(0xFFFFA726)
    "crypto" -> Color(0xFFAB47BC)
    "dex", "dexload" -> Color(0xFF26A69A)
    "screen" -> Color(0xFF5E35B1)
    "ui" -> Color(0xFF00796B)
    else -> Color(0xFF78909C)
}

/** Texto de la línea compacta de ganchos no disponibles. */
internal fun unavailableSummary(n: Int): String =
    if (n == 1) "1 gancho no disponible en esta versión de Android" else "$n ganchos no disponibles en esta versión de Android"

/** Resumen de la línea: los no disponibles avisan; los desactivados por opción solo se cuentan aparte. */
internal fun hooksSummary(unavailable: Int, disabled: Int): String = when {
    unavailable > 0 && disabled > 0 -> unavailableSummary(unavailable) + " · $disabled desactivado" + (if (disabled == 1) "" else "s") + " por opción"
    unavailable > 0 -> unavailableSummary(unavailable)
    else -> "$disabled gancho" + (if (disabled == 1) "" else "s") + " desactivado" + (if (disabled == 1) "" else "s") + " por opción"
}

/** Línea compacta "N ganchos no disponibles…" (más los desactivados por opción); al tocarla lista los nombres. */
@Composable
internal fun UnavailableHooksLine(names: List<String>, disabled: List<String> = emptyList()) {
    if (names.isEmpty() && disabled.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 2.dp)) {
        Text(
            hooksSummary(names.size, disabled.size) + if (open) " ▾" else " ▸",
            fontSize = 11.sp, color = if (names.isEmpty()) Color.Gray else Color(0xFFFFA726),
        )
        if (open) {
            names.forEach { Text("  · $it", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Color.Gray) }
            disabled.forEach { Text("  · $it (desactivado por opción)", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = Color.Gray) }
        }
    }
}

/** Pestaña Eventos: lista con chip de categoría, filtro por categoría y detalle al tocar. */
@Composable
internal fun EventsPanel(feed: EventsFeed, names: NameResolver = NameResolver.Raw, onFollow: (Follow) -> Unit = {}) {
    val rows by feed.rows.collectAsState()
    val defs by feed.defs.collectAsState()
    val threads by feed.threads.collectAsState()
    val category by feed.category.collectAsState()
    val follow by feed.follow.collectAsState()
    val detail by feed.detail.collectAsState()
    val listState = rememberLazyListState()

    val categories = remember(defs) {
        defs.values.map { it.category }.filter { it != HookToNetChunk.CATEGORY }.distinct().sorted()
    }
    LaunchedEffect(rows.size, rows.lastOrNull()?.seq, follow) {
        if (follow && rows.isNotEmpty()) listState.scrollToItem(rows.lastIndex)
    }
    // Subir con el dedo pausa el seguimiento (si no, el autoscroll pelea con el usuario).
    val stopFollow = remember(feed) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) feed.follow.value = false
                return Offset.Zero
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = category == null, onClick = { feed.category.value = null }, label = { Text("Todos", fontSize = 11.sp) })
            categories.forEach { c ->
                FilterChip(
                    selected = category == c, onClick = { feed.category.value = c },
                    label = { Text(categoryLabel(c), fontSize = 11.sp) }, modifier = Modifier.padding(start = 4.dp),
                )
            }
            TextButton(onClick = { feed.follow.value = !follow }) { Text(if (follow) "Pausar" else "Seguir") }
        }
        UnavailableHooksLine(remember(defs) { unavailableHooks(defs, net = false) }, remember(defs) { disabledHooks(defs, net = false) })
        androidx.compose.material3.HorizontalDivider()
        if (rows.isEmpty()) {
            Text("Sin eventos todavía.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds().nestedScroll(stopFollow)) {
            items(rows, key = { it.seq }) { row ->
                val cat = defs[row.hook.hookId]?.category ?: "?"
                // El formato (con retrace de excepciones) va fuera del hilo principal.
                val line by produceState("…", row.seq, defs, names) { value = withContext(Dispatchers.Default) { NetFormat.eventLine(row.hook, defs, names) } }
                Row(
                    Modifier.fillMaxWidth().clickable { feed.detail.value = row }.padding(vertical = 1.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        categoryLabel(cat), fontSize = 9.sp, color = Color.White,
                        modifier = Modifier
                            .background(categoryColor(cat), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                    Text(
                        " " + line,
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
                    TextButton(onClick = { feed.detail.value = null }) { Text("Cerrar") }
                }
                SelectionContainer {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        NetFormat.eventDetail(d, defs, threads, names).forEach {
                            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)
                        }
                        FollowButtons(followTargets(d.hook), names, onFollow)
                    }
                }
            }
        }
        Text("mostrando ${rows.size}" + if (follow) " · siguiendo" else "", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 2.dp))
    }
}
