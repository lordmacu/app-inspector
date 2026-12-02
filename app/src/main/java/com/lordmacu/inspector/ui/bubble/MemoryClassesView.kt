package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.memory.HeapHisto
import com.lordmacu.inspector.memory.HistoDiff
import com.lordmacu.inspector.wire.HistoRow

/** Clases: instantánea del heap (histograma), comparación con la anterior y apertura de una clase por nombre. */
@Composable
internal fun MemoryClassesView(env: MemEnv, st: MemoryUiState) {
    var query by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(0) }
    var picked by remember { mutableStateOf<String?>(null) }
    var openName by remember { mutableStateOf("") }
    val busy = st.histo.state == MemState.Loading

    Column(Modifier.fillMaxSize()) {
        Notice(pauseNotice(st.lastPauseNs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !busy, onClick = {
                picked = null; page = 0; st.showGrowth = false
                st.histo.loader.start({ it.isEmpty() }) {
                    env.source.histogram().also { r -> st.prevRows = st.rows; st.rows = r.value; st.lastPauseNs = r.pauseNs }
                }
            }) { Text("Instantánea") }
            TextButton(
                enabled = !busy && st.prevRows != null && st.rows != null,
                onClick = { st.showGrowth = !st.showGrowth; page = 0 },
            ) { Text(if (st.showGrowth) "Ver clases" else "Comparar con la anterior") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = openName, onValueChange = { openName = it }, singleLine = true, modifier = Modifier.weight(1f),
                placeholder = { Text("Abrir clase… (nombre real)", fontSize = 12.sp) }, textStyle = TextStyle(fontSize = 12.sp),
            )
            TextButton(enabled = openName.isNotBlank(), onClick = { st.openObject(ObjReq.Statics(openName.trim())) }) { Text("Estáticos") }
        }
        // Autocompleta con los nombres del último histograma.
        val known = st.rows
        if (openName.length >= 2 && known != null) {
            val sug = remember(openName, known) {
                known.map { it.classSig }.filter { it.contains(openName, ignoreCase = true) && it != openName }.distinct().take(4)
            }
            sug.forEach { n -> ClickRow(n, { openName = n }, 11) }
        }
        OutlinedTextField(
            value = query, onValueChange = { query = it; page = 0 }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Filtrar por nombre de clase", fontSize = 12.sp) }, textStyle = TextStyle(fontSize = 12.sp),
        )
        val rows = st.rows
        if (st.showGrowth && st.prevRows != null && rows != null) {
            val growth = remember(st.prevRows, rows) {
                growthRows(HistoDiff.diff(HeapHisto(0, 0, 0, 0, 0, st.prevRows!!), HeapHisto(0, 0, 0, 0, 0, rows)), env.names)
            }.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
            if (growth.isEmpty()) Text("Sin cambios entre las dos instantáneas.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(growth) { g -> ClickRow(g.name + "\n  " + g.text, { picked = g.classSig }) ; PickedRow(picked == g.classSig, g.classSig, st) }
            }
        } else {
            StateView(st.histo.state, { st.histo.loader.cancel() }, "El heap no devolvió clases") { _, info ->
                info?.let { Notice(it) }
                val all = remember(rows, query) { histoRows(rows ?: emptyList(), env.names, query, Int.MAX_VALUE) }
                if (all.isEmpty()) Text("Ninguna clase coincide con el filtro.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
                val p = pageOf(all.size, page, MemoryLimits.HISTO_PAGE)
                PagerRow(p, { page = it }, page.coerceIn(0, maxOf(0, (all.size - 1) / MemoryLimits.HISTO_PAGE)))
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(all.subList(p.from, p.to)) { h ->
                        ClickRow(h.name + "\n  " + h.text, { picked = if (picked == h.classSig) null else h.classSig })
                        PickedRow(picked == h.classSig, h.classSig, st)
                    }
                }
            }
            if (rows == null && st.histo.state == MemState.Idle) {
                Text("Toca Instantánea para ver qué clases ocupan memoria. Después toca una clase para ver sus instancias o sus estáticos.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
        }
    }
}

@Composable
private fun PickedRow(show: Boolean, classSig: String, st: MemoryUiState) {
    if (!show) return
    Row(Modifier.padding(start = 8.dp)) {
        TextButton(onClick = { st.openObject(ObjReq.Instances(classSig)) }) { Text("Instancias") }
        TextButton(onClick = { st.openObject(ObjReq.Statics(classSig)) }) { Text("Estáticos") }
    }
}
