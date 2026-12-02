package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.NameResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val KindColor = mapOf(
    ScreenKind.ACTIVITY to Color(0xFF3949AB), ScreenKind.FRAGMENT to Color(0xFF00796B), ScreenKind.NAV to Color(0xFF6A1B9A),
    ScreenKind.DIALOG to Color(0xFFB23C00), ScreenKind.WINDOW to Color(0xFF546E7A), ScreenKind.A11Y to Color(0xFF546E7A),
)
internal val Amber = Color(0xFFFFC107)
internal val Muted = Color(0xFFB0B7BE)  // sobre el fondo oscuro del panel: >= 7:1

/** Mapping del app (si lo hay) y el resolvedor de nombres que sale de él; se carga en IO. */
@Composable
internal fun rememberNames(ctrl: BubbleController, pkg: String): NameResolver {
    val d by produceState<Deobfuscator?>(null, pkg) { value = withContext(Dispatchers.IO) { ctrl.deobfuscatorFor(pkg) } }
    return remember(d) { NameResolver.of(d) }
}

/** Sondeo cada segundo de los tramos y toques de la sesión, solo mientras la pestaña está en pantalla. */
@Composable
internal fun rememberUiData(ctrl: BubbleController, pkg: String, sessionId: Long): UiData? {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val data by produceState<UiData?>(null, store, sessionId) {
        while (true) {
            runCatching { withContext(Dispatchers.IO) { loadUiData(store, sessionId) } }.onSuccess { value = it }
            delay(1000)
        }
    }
    return data
}

/** Pestaña Pantallas: "Ahora" arriba y la línea de tiempo con sangría; tocar un tramo filtra la Traza a sus eventos. */
@Composable
internal fun ScreensPanel(ctrl: BubbleController, pkg: String, live: LiveSession, onOpenTrace: (TraceFilter) -> Unit) {
    val names = rememberNames(ctrl, pkg)
    val data = rememberUiData(ctrl, pkg, live.sessionId)
    Column(Modifier.fillMaxSize()) {
        live.screenHooks?.let {
            Text(
                it, fontSize = 11.sp, color = Color.Black,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).background(Amber, RoundedCornerShape(6.dp)).padding(6.dp),
            )
        }
        if (data == null) {
            Text("Leyendo las pantallas…", fontSize = 12.sp, color = Muted, modifier = Modifier.padding(8.dp))
            return@Column
        }
        Text(
            nowText(data.open, names), fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(vertical = 4.dp).semantics { contentDescription = nowText(data.open, names) },
        )
        val rows = remember(data, names) { screenRows(data.spans, names, data.now, data.tapTimes) }
        if (rows.isEmpty()) {
            Text(
                "Sin pantallas todavía. Se registran con los ganchos de Activity, Fragment, diálogo y navegación; " +
                    "abre otra pantalla en la app.",
                fontSize = 12.sp, color = Muted, modifier = Modifier.padding(8.dp),
            )
        }
        val listState = rememberLazyListState()
        LaunchedEffect(rows.size) { if (rows.isNotEmpty()) listState.scrollToItem(rows.lastIndex) }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(rows, key = { it.span.id }) { r -> ScreenRowView(r, data, names, live, onOpenTrace) }
        }
        Text(
            "Tocar un tramo muestra su traza. “toque → navegación (inferido)” = la pantalla cambió ≤ 0,7 s después de un toque; " +
                "se deduce por el tiempo, no se midió. Los toques medidos son solo clics de Views.",
            fontSize = 10.sp, lineHeight = 12.sp, color = Muted, modifier = Modifier.padding(vertical = 2.dp),
        )
    }
}

@Composable
private fun ScreenRowView(r: ScreenRow, data: UiData, names: NameResolver, live: LiveSession, onOpenTrace: (TraceFilter) -> Unit) {
    val s = r.span
    // Eventos de traza con seq > startSeq y <= endSeq (los abiertos llegan hasta lo grabado hasta ahora).
    val range = (s.startSeq + 1)..(s.endSeq ?: maxOf(live.eventCount, s.startSeq + 1))
    val full = screenFullName(s, names)
    val desc = "${r.kindLabel} $full, ${r.ago}, ${r.duration}" + (if (r.inferredTap) ", toque inferido antes" else "") + ". Tocar para ver su traza"
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { onOpenTrace(TraceFilter(range, r.title)) }
            .padding(start = (r.indent * 14).dp, top = 3.dp, bottom = 3.dp)
            .semantics(mergeDescendants = true) { contentDescription = desc },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                r.kindLabel, fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Bold,
                modifier = Modifier.background(KindColor.getValue(s.kind), RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
            Text(
                " " + r.title, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f),
            )
            Text(if (r.open) "● abierta" else r.duration, fontSize = 11.sp, color = if (r.open) Color(0xFF81C784) else Muted)
        }
        Text(
            r.ago + (if (full != r.title) " · $full" else "") + (if (s.kind != ScreenKind.NAV && s.startSeq > 0) " · traza #${s.startSeq}" else ""),
            fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (r.inferredTap) Text("toque → navegación (inferido)", fontSize = 10.sp, color = Amber)
    }
}
