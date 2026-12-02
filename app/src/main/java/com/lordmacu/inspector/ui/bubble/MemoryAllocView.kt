package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.memory.AllocRun

/**
 * Asignaciones: graba unos segundos (VMObjectAlloc muestreado) y muestra qué clases y qué sitios del código asignaron más.
 * La grabación vive en [MemoryUiState]: cambiar de subvista o de pestaña no la cancela.
 */
@Composable
internal fun MemoryAllocView(env: MemEnv, st: MemoryUiState) {
    val recording = st.allocRunning
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Duración:", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
            listOf(5, 10, 30).forEach { FilterChip(st.allocSeconds == it, { if (!recording) st.allocSeconds = it }, { Text("$it s", fontSize = 12.sp) }, Modifier.padding(end = 4.dp)) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Muestreo:", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
            listOf(16, 64, 256).forEach { FilterChip(st.allocEvery == it, { if (!recording) st.allocEvery = it }, { Text("1 de $it", fontSize = 12.sp) }, Modifier.padding(end = 4.dp)) }
        }
        Notice("Mientras graba, la app va unas 3 veces más lenta al crear objetos (con cualquier muestreo). Los conteos son aproximados (≈). Puedes cambiar de pestaña: la grabación sigue.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !recording, onClick = { st.startAlloc(env.repo) }) { Text("Grabar") }
            TextButton(enabled = recording, onClick = { st.stopAlloc() }) { Text("Detener") }
            TextButton(enabled = recording, onClick = { st.cancelAlloc() }) { Text("Cancelar") }
        }
        st.allocLeft?.let {
            Text("Grabando… (${it} s)", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
            LinearProgressIndicator(progress = { 1f - it.toFloat() / st.allocSeconds }, modifier = Modifier.fillMaxWidth().padding(8.dp))
        }
        st.allocError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        st.allocResult?.let { AllocResult(it, st.allocTab, { t -> st.allocTab = t }, env) }
        if (st.allocResult == null && !recording && st.allocError == null) Text("Toca Grabar y usa la app: verás qué clases y qué líneas de código asignan más objetos.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
    }
}

@Composable
private fun AllocResult(r: AllocRun, tab: Int, onTab: (Int) -> Unit, env: MemEnv) {
    val scaled = r.sampleEvery > 1
    Text(
        "${r.totalCount} objetos · ${formatBytes(r.totalBytes)} en ${r.durationNs / 1_000_000} ms · muestreados ${r.sampled}" + if (r.lost > 0) " · perdidos ${r.lost}" else "",
        fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 8.dp),
    )
    Row {
        FilterChip(tab == 0, { onTab(0) }, { Text("Por clase", fontSize = 12.sp) }, Modifier.padding(end = 4.dp))
        FilterChip(tab == 1, { onTab(1) }, { Text("Por sitio", fontSize = 12.sp) })
    }
    // Las listas ya vienen ordenadas y acotadas (MemoryUiState.startAlloc, fuera de Main).
    if (tab == 0) {
        LazyColumn(Modifier.fillMaxWidth()) {
            items(r.classes) { c ->
                Text(
                    typeName(c.classSig, env.names) + "\n  " + allocCounts(c.count, c.bytes, scaled),
                    fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    } else {
        LazyColumn(Modifier.fillMaxWidth()) {
            items(r.sites) { s ->
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Text(typeName(s.classSig, env.names) + "  " + allocCounts(s.count, s.bytes, scaled), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    s.frames.take(4).forEach { f ->
                        Text(
                            "  " + f.cls.removePrefix("L").removeSuffix(";").replace('/', '.').substringAfterLast('.') + "." + f.method + if (f.line > 0) ":${f.line}" else "",
                            fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color.Gray,
                        )
                    }
                }
            }
        }
    }
}
