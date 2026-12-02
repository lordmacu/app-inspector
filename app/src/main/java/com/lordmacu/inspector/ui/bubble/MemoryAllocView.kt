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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.memory.AllocRun
import com.lordmacu.inspector.memory.MemoryException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/** "≈1000 · 16 KB" (≈ cuando el muestreo escala los conteos). */
internal fun allocCounts(count: Long, bytes: Long, scaled: Boolean) = (if (scaled) "≈" else "") + count + " · " + formatBytes(bytes)

/** Asignaciones: graba unos segundos (VMObjectAlloc muestreado) y muestra qué clases y qué sitios del código asignaron más. */
@Composable
internal fun MemoryAllocView(env: MemEnv, st: MemoryUiState) {
    val scope = rememberCoroutineScope()
    var seconds by remember { mutableStateOf(10) }
    var every by remember { mutableStateOf(64) }
    var left by remember { mutableStateOf<Int?>(null) }   // cuenta regresiva; null = sin grabar
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf(0) }
    val stop = remember { MutableSharedFlow<Unit>(replay = 1) }
    LaunchedEffect(left != null) {
        while (left != null) { delay(1000); left = left?.let { it - 1 }?.coerceAtLeast(0) }
    }
    val recording = job != null

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Duración:", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
            listOf(5, 10, 30).forEach { FilterChip(seconds == it, { if (!recording) seconds = it }, { Text("$it s", fontSize = 12.sp) }, Modifier.padding(end = 4.dp)) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Muestreo:", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
            listOf(16, 64, 256).forEach { FilterChip(every == it, { if (!recording) every = it }, { Text("1 de $it", fontSize = 12.sp) }, Modifier.padding(end = 4.dp)) }
        }
        Notice("Mientras graba la app va más lenta. Con muestreo mayor es más liviano y los conteos son aproximados (≈).")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !recording, onClick = {
                error = null; left = seconds; st.allocResult = null; stop.resetReplayCache()
                job = scope.launch {
                    try {
                        st.allocResult = env.repo.alloc(seconds, every, stop)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: MemoryException) {
                        error = e.message
                    } catch (e: Exception) {
                        error = GENERIC_ERROR
                    } finally { left = null; job = null }
                }
            }) { Text("Grabar") }
            TextButton(enabled = recording, onClick = { stop.tryEmit(Unit) }) { Text("Detener") }
            TextButton(enabled = recording, onClick = { job?.cancel() }) { Text("Cancelar") }
        }
        left?.let {
            Text("Grabando… quedan $it s", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
            LinearProgressIndicator(progress = { 1f - it.toFloat() / seconds }, modifier = Modifier.fillMaxWidth().padding(8.dp))
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        st.allocResult?.let { AllocResult(it, tab, { tab = it }, env) }
        if (st.allocResult == null && !recording && error == null) Text("Toca Grabar y usa la app: verás qué clases y qué líneas de código asignan más objetos.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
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
    if (tab == 0) {
        LazyColumn(Modifier.fillMaxWidth()) {
            items(r.classes.sortedByDescending { it.count }.take(MemoryLimits.HISTO_PAGE)) { c ->
                Text(
                    typeName(c.classSig, env.names) + "\n  " + allocCounts(c.count, c.bytes, scaled),
                    fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    } else {
        LazyColumn(Modifier.fillMaxWidth()) {
            items(r.sites.sortedByDescending { it.count }.take(MemoryLimits.HISTO_PAGE)) { s ->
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
