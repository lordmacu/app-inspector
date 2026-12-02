package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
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

/** Lo que necesitan las vistas de Memoria: consultas con nombres reales y el resolutor para formatear. */
internal class MemEnv(val repo: MemoryRepo, val source: RepoMemorySource, val names: NameResolver)

/** Un pedido a la vez con su estado observable. */
internal class Slot<T>(scope: CoroutineScope) {
    var state by mutableStateOf<MemState<T>>(MemState.Idle)
    val loader = MemLoader<T>(scope) { state = it }
}

/** Qué mostrar en la subvista Objetos. */
internal sealed interface ObjReq {
    data class Instances(val classSig: String) : ObjReq
    data class Statics(val classSig: String) : ObjReq
    data class Handle(val handle: Long, val label: String) : ObjReq
    data class Obj(val obj: HeapObj) : ObjReq
}

internal enum class MemSub(val label: String) { CLASES("Clases"), OBJETOS("Objetos"), TEXTO("Texto"), CAPTURAS("Capturas"), ASIGNACIONES("Asignaciones") }

/** Estado de la pestaña: sobrevive al cambio de subvista (histograma, búsqueda y navegación no se pierden). */
internal class MemoryUiState(scope: CoroutineScope) {
    var sub by mutableStateOf(MemSub.CLASES)
    var objReq by mutableStateOf<ObjReq?>(null)
    val histo = Slot<List<HistoRow>>(scope)
    var rows by mutableStateOf<List<HistoRow>?>(null)
    var prevRows by mutableStateOf<List<HistoRow>?>(null)
    var lastPauseNs by mutableStateOf<Long?>(null)
    var showGrowth by mutableStateOf(false)
    val text = Slot<List<TextHit>>(scope)
    var textOpts by mutableStateOf(TextOptions(""))
    var textLastPauseNs by mutableStateOf<Long?>(null)
    val os = ObjectSession(scope)
    val browser get() = os.browser
    val inst = Slot<List<HeapObj>>(scope)
    val first = Slot<HeapObj>(scope)   // carga inicial de estáticos / handle
    var loadedFor by mutableStateOf<ObjReq?>(null)
    var allocResult by mutableStateOf<com.lordmacu.inspector.memory.AllocRun?>(null)

    fun openObject(req: ObjReq) { objReq = req; loadedFor = null; browser.reset(); sub = MemSub.OBJETOS }
}

@Composable
internal fun MemoryPanel(ctrl: BubbleController, pkg: String, live: LiveSession, draft: CaptureConfig?, onDraftUsed: () -> Unit) {
    if (live.memCaps == 0) {
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Esta app no tiene Memoria disponible: el agente es de una versión anterior.")
            Text("Relánzala con el Inspector actualizado para usar Memoria.", fontSize = 12.sp, color = Color.Gray)
            Button(onClick = { ctrl.relaunch(pkg, false) }) { Text("Relanzar con inspector") }
        }
        return
    }
    val scope = rememberCoroutineScope()
    val st = remember(pkg, live.sessionId) { MemoryUiState(scope) }
    // La conexión puede cambiar (reconexión): el pid y las capacidades invalidan el repositorio.
    val env by produceState<MemEnv?>(null, pkg, live.sessionId, live.pid, live.memCaps) {
        value = withContext(Dispatchers.IO) { runCatching { ctrl.memoryEnv(pkg, live.sessionId) }.getOrNull() }
    }
    LaunchedEffect(draft) { if (draft != null) st.sub = MemSub.CAPTURAS }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            MemSub.entries.forEach { t ->
                TextButton(
                    onClick = { st.sub = t }, enabled = st.sub != t,
                    modifier = Modifier.semantics { contentDescription = if (st.sub == t) "Memoria: ${t.label}, abierta" else "Memoria: abrir ${t.label}" },
                ) { Text(t.label, fontSize = 13.sp) }
            }
        }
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
    Text(
        text, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = fontSize.sp, lineHeight = (fontSize + 3).sp,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 5.dp),
    )
}

@Composable
internal fun ClickRow(text: String, onClick: () -> Unit, fontSize: Int = 12) = ClickRow(androidx.compose.ui.text.AnnotatedString(text), onClick, fontSize)
