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
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.memory.HeapHisto
import com.lordmacu.inspector.memory.HistoDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val DEBOUNCE_MS = 200L

/** Clases: instantánea del heap (histograma), comparación con la anterior y apertura de una clase por nombre (Instancias o Estáticos). */
@Composable
internal fun MemoryClassesView(env: MemEnv, st: MemoryUiState) {
    val busy = st.histo.state == MemState.Loading
    // Filtro, orden y nombres reales fuera de Main, con espera de ~200 ms entre teclas.
    val shown by produceState(if (st.classQuery.isBlank()) st.histoItems else emptyList(), st.histoItems, st.classQuery) {
        if (st.classQuery.isNotBlank()) delay(DEBOUNCE_MS)
        value = withContext(Dispatchers.Default) {
            val q = st.classQuery.trim()
            if (q.isEmpty()) st.histoItems else st.histoItems.filter { it.name.contains(q, ignoreCase = true) }
        }
    }
    val growth by produceState(emptyList<GrowthRow>(), st.showGrowth, st.prevRows, st.rows, st.classQuery) {
        val prev = st.prevRows; val cur = st.rows
        if (!st.showGrowth || prev == null || cur == null) { value = emptyList(); return@produceState }
        delay(DEBOUNCE_MS)
        value = withContext(Dispatchers.Default) {
            val q = st.classQuery.trim()
            // El filtro va antes del tope de 100 filas.
            growthRows(HistoDiff.diff(HeapHisto(0, 0, 0, 0, 0, prev), HeapHisto(0, 0, 0, 0, 0, cur)), env.names, Int.MAX_VALUE)
                .filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }.take(MemoryLimits.HISTO_PAGE)
        }
    }
    val suggestions by produceState(emptyList<String>(), st.openName, st.histoItems) {
        delay(DEBOUNCE_MS)
        value = withContext(Dispatchers.Default) { env.suggestClasses(st.openName.trim(), st.histoItems.map { it.name }) }
    }

    Column(Modifier.fillMaxSize()) {
        Notice(pauseNotice(st.lastPauseNs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !busy, onClick = {
                st.pickedClass = null; st.classPage = 0; st.showGrowth = false
                st.histo.loader.start({ it.isEmpty() }) {
                    env.source.histogram().also { r ->
                        val items = withContext(Dispatchers.Default) { histoRows(r.value, env.names, "", Int.MAX_VALUE) }
                        st.prevRows = st.rows; st.rows = r.value; st.histoItems = items; st.lastPauseNs = r.pauseNs
                    }
                }
            }) { Text("Instantánea") }
            TextButton(
                enabled = !busy && st.prevRows != null && st.rows != null,
                onClick = { st.showGrowth = !st.showGrowth; st.classPage = 0 },
            ) { Text(if (st.showGrowth) "Ver clases" else "Comparar con la anterior") }
        }
        OutlinedTextField(
            value = st.openName, onValueChange = { st.openName = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Abrir clase… (nombre real)", fontSize = 12.sp) }, textStyle = TextStyle(fontSize = 12.sp),
        )
        Row {
            TextButton(enabled = st.openName.isNotBlank(), onClick = { st.openObject(ObjReq.Instances(st.openName.trim())) }) { Text("Instancias") }
            TextButton(enabled = st.openName.isNotBlank(), onClick = { st.openObject(ObjReq.Statics(st.openName.trim())) }) { Text("Estáticos") }
        }
        suggestions.forEach { n -> ClickRow(n, { st.openName = n }, 11) }
        OutlinedTextField(
            value = st.classQuery, onValueChange = { st.classQuery = it; st.classPage = 0 }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Filtrar por nombre de clase", fontSize = 12.sp) }, textStyle = TextStyle(fontSize = 12.sp),
        )
        val rows = st.rows
        if (st.showGrowth && st.prevRows != null && rows != null) {
            if (growth.isEmpty()) Text("Sin cambios que mostrar entre las dos instantáneas.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(growth) { g ->
                    ClickRow(g.name + "\n  " + g.text, { st.pickedClass = if (st.pickedClass == g.classSig) null else g.classSig })
                    PickedRow(st.pickedClass == g.classSig, g.classSig, st)
                }
            }
        } else {
            StateView(st.histo.state, { st.histo.loader.cancel() }, "El heap no devolvió clases") { _, info ->
                info?.let { Notice(it) }
                if ((rows?.size ?: 0) >= MemoryLimits.HISTO_TOP) Notice("Se muestran las ${MemoryLimits.HISTO_TOP} clases más grandes; para otra, escríbela en Abrir clase…")
                if (shown.isEmpty()) Text("Ninguna clase coincide con el filtro.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
                val p = pageOf(shown.size, st.classPage, MemoryLimits.HISTO_PAGE)
                PagerRow(p, { st.classPage = it }, st.classPage.coerceIn(0, maxOf(0, (shown.size - 1) / MemoryLimits.HISTO_PAGE)))
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(shown.subList(p.from, p.to)) { h ->
                        ClickRow(h.name + "\n  " + h.text, { st.pickedClass = if (st.pickedClass == h.classSig) null else h.classSig })
                        PickedRow(st.pickedClass == h.classSig, h.classSig, st)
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
