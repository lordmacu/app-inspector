package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.clickable
import com.lordmacu.inspector.service.SessionState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.memory.RepoMemorySource
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.HistoRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class MemUnavailable { DISCONNECTED, ENDED, OLD_AGENT, NOT_READY }

/** Por qué no hay Memoria cuando `memCaps == 0`. */
internal fun memUnavailableKind(state: SessionState, helloVersion: Int) = when {
    state == SessionState.DISCONNECTED -> MemUnavailable.DISCONNECTED
    state == SessionState.ENDED || state == SessionState.FAILED -> MemUnavailable.ENDED
    helloVersion in 1..2 -> MemUnavailable.OLD_AGENT
    else -> MemUnavailable.NOT_READY
}

@Composable
internal fun MemoryPanel(ctrl: BubbleController, pkg: String, live: LiveSession, draft: CaptureConfig?, onDraftUsed: () -> Unit) {
    if (live.memCaps == 0) {
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (memUnavailableKind(live.state, live.helloVersion)) {
                MemUnavailable.DISCONNECTED -> Text("La app no está conectada: vuelve a conectarla para usar Memoria.")
                MemUnavailable.ENDED -> Text("La sesión terminó; lanza la app de nuevo con el inspector.")
                MemUnavailable.OLD_AGENT -> {
                    Text("Esta app no tiene Memoria disponible: el agente es de una versión anterior.")
                    Text("Relánzala con el Inspector actualizado para usar Memoria.", fontSize = 12.sp, color = Color.Gray)
                    Button(onClick = { ctrl.relaunch(pkg, false) }) { Text("Relanzar con inspector") }
                }
                MemUnavailable.NOT_READY -> Text("La Memoria todavía no está lista en esta app; reintenta en un momento.")
            }
        }
        return
    }
    val st = remember(pkg, live.sessionId) { ctrl.memoryState(pkg, live.sessionId) }
    // La conexión puede cambiar (reconexión): el pid y las capacidades invalidan el repositorio.
    val env by produceState<MemEnv?>(null, pkg, live.sessionId, live.pid, live.memCaps) {
        value = withContext(Dispatchers.IO) { runCatching { ctrl.memoryEnv(pkg, live.sessionId) }.getOrNull() }
    }
    LaunchedEffect(draft) { if (draft != null) st.sub = MemSub.CAPTURAS }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            MemSub.entries.forEach { t ->
                FilterChip(
                    selected = st.sub == t, onClick = { st.sub = t }, label = { Text(t.label, fontSize = 13.sp) },
                    modifier = Modifier.padding(end = 4.dp).semantics { contentDescription = if (st.sub == t) "Memoria: ${t.label}, abierta" else "Memoria: abrir ${t.label}" },
                )
            }
        }
        if (st.allocRunning && st.sub != MemSub.ASIGNACIONES) Notice("Grabando asignaciones… (${st.allocLeft} s)")
        val e = env
        if (e == null && st.sub != MemSub.CAPTURAS) {
            Text("Sin conexión con el agente de la app. Si se reconectó, vuelve a abrir la pestaña.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
            return@Column
        }
        Column(Modifier.weight(1f).fillMaxWidth()) {
            when (st.sub) {
                MemSub.CLASES -> MemoryClassesView(e!!, st)
                MemSub.OBJETOS -> MemoryObjectView(e!!, st)
                MemSub.TEXTO -> MemoryTextView(e!!, st)
                MemSub.CAPTURAS -> MemoryCapturesView(ctrl, pkg, live, e, draft, onDraftUsed, st)
                MemSub.ASIGNACIONES -> MemoryAllocView(e!!, st)
            }
        }
    }
}

// ---------- Piezas comunes ----------

/** Pintado estándar de un [MemState]: avance con "Cancelar" (el agente no cancela), errores y vacío. */
@Composable
internal fun <T> StateView(
    s: MemState<T>, onCancel: () -> Unit, emptyText: String = "Sin resultados",
    content: @Composable (T, String?) -> Unit,
) {
    when (s) {
        MemState.Idle -> {}
        MemState.Loading -> Column(Modifier.fillMaxWidth().padding(8.dp)) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Consultando la app…", fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onCancel) { Text("Cancelar") }
            }
            Text("Cancelar deja de esperar; el agente termina la consulta en curso.", fontSize = 11.sp, color = Color.Gray)
        }
        MemState.Empty -> Text(emptyText, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        is MemState.Unsupported -> Text(s.message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        is MemState.Failed -> Text(s.message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        is MemState.Data -> {
            val pause = if (s.pauseNs > 0) "pausa de la app: ${(s.pauseNs + 500_000) / 1_000_000} ms" else null
            val info = listOfNotNull(s.notice, pause).joinToString(" · ").ifEmpty { null }
            content(s.value, info)
        }
    }
}

@Composable
internal fun Notice(text: String) = Text(text, fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))

/** "‹ 1–100 de 350 ›" para listas acotadas. */
@Composable
internal fun PagerRow(p: Page, onPage: (Int) -> Unit, page: Int) {
    if (p.total <= MemoryLimits.ARRAY_PAGE) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onPage(page - 1) }, enabled = p.hasPrev) { Text("‹ Anterior") }
        Text(p.label, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { onPage(page + 1) }, enabled = p.hasNext) { Text("Siguiente ›") }
    }
}

@Composable
internal fun ClickRow(text: androidx.compose.ui.text.AnnotatedString, onClick: () -> Unit, fontSize: Int = 12) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 5.dp), contentAlignment = Alignment.CenterStart) {
        Text(text, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = fontSize.sp, lineHeight = (fontSize + 3).sp)
    }
}

@Composable
internal fun ClickRow(text: String, onClick: () -> Unit, fontSize: Int = 12) = ClickRow(androidx.compose.ui.text.AnnotatedString(text), onClick, fontSize)
