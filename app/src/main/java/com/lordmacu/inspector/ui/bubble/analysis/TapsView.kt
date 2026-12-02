package com.lordmacu.inspector.ui.bubble.analysis

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.analysis.Tap
import com.lordmacu.inspector.analysis.TapDetail
import com.lordmacu.inspector.analysis.ThreadSlice
import com.lordmacu.inspector.ui.NameResolver

/**
 * "¿Qué corrió cuando toqué esto?": la lista de toques (y cambios de pantalla, "→ pantalla") y, al elegir uno, los hilos que
 * corrieron en su ventana con sus métodos principales. Un ancla aproximada (cambio de pantalla) se avisa. Sin estado propio:
 * [selected]/[detail]/[error]/[progress] los pone quien la aloje.
 */
@Composable
internal fun TapsView(
    taps: List<Tap>, names: NameResolver, selected: Int?, detail: TapDetail?, error: String?, progress: String?,
    onSelect: (Int) -> Unit, onBack: () -> Unit, clock: ((Long) -> String)? = null,
) {
    Column(Modifier.fillMaxSize()) {
        progress?.let { Text(it, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        if (selected == null || detail == null) {
            if (taps.isEmpty()) Text("Aún no hay toques ni cambios de pantalla en esta sesión. Toca algo en la app con la traza activa.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                items(taps, key = { it.index }) { t ->
                    Text(tapRow(t, names, clock), fontSize = 13.sp, modifier = Modifier.fillMaxWidth().clickable { onSelect(t.index) }.padding(horizontal = 8.dp, vertical = 6.dp))
                }
            }
        } else {
            TextButton(onClick = onBack) { Text("← Toques") }
            Text(tapRow(detail.tap, names, clock), fontSize = 13.sp, modifier = Modifier.padding(horizontal = 8.dp))
            if (detail.run.approximate) Text("Instante aproximado: un cambio de pantalla no es un toque medido.", fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp))
            if (detail.truncated) Text("Ventana demasiado grande: solo se leyó una parte.", fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                items(detail.threads, key = { "${it.tid}@${it.from}" }) { t ->
                    Column(Modifier.padding(8.dp)) {
                        Text(sliceLabel(ThreadSlice(t.tid, t.from, t.to, t.via, t.hop), t.name), fontSize = 13.sp)
                        t.methods.take(10).forEach {
                            Text("${durationText(it.totalNs)}  ${it.name} ×${it.calls}", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                if (detail.others.isNotEmpty()) item {
                    Column(Modifier.padding(8.dp)) {
                        Text("Otros hilos activos (sin relación demostrada con el toque)", fontSize = 12.sp)
                        detail.others.forEach { Text("${it.name} · ${it.events} eventos", fontSize = 11.sp) }
                    }
                }
            }
        }
    }
}
