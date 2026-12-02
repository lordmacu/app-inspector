package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.store.TraceQuery

/** Texto + chip de hilo + chip de pantalla; el estado ("Buscando…", "Sin resultados") lo pone quien llama. */
@Composable
internal fun TraceFilterBar(
    q: TraceQuery, onQuery: (TraceQuery) -> Unit, threads: Map<Int, String>, screens: List<ScreenSpan>,
    busy: Boolean, status: String?, onCancel: () -> Unit,
) {
    var threadMenu by remember { mutableStateOf(false) }
    var screenMenu by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = q.text ?: "", onValueChange = { onQuery(q.copy(text = it.ifEmpty { null })) }, singleLine = true,
        placeholder = { Text("Buscar clase o método (toda la sesión)", fontSize = 12.sp) },
        textStyle = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        val tid = q.tids.firstOrNull()
        FilterChip(selected = tid != null, onClick = { threadMenu = true }, label = { Text(if (tid != null) "Hilo: ${threads[tid] ?: tid}" else "Hilo", fontSize = 11.sp) })
        DropdownMenu(threadMenu, { threadMenu = false }) {
            DropdownMenuItem(text = { Text("Todos") }, onClick = { threadMenu = false; onQuery(q.copy(tids = emptySet())) })
            threads.entries.sortedBy { it.value }.forEach { (t, n) ->
                DropdownMenuItem(text = { Text("$n ($t)") }, onClick = { threadMenu = false; onQuery(q.copy(tids = setOf(t))) })
            }
        }
        val sc = screens.firstOrNull { q.seqRange == it.startSeq..(it.endSeq ?: Long.MAX_VALUE) }
        FilterChip(
            selected = q.seqRange != null, onClick = { screenMenu = true }, modifier = Modifier.padding(start = 4.dp),
            label = { Text(if (q.seqRange != null) "Pantalla: ${sc?.name ?: "tramo"}" else "Pantalla", fontSize = 11.sp) },
        )
        DropdownMenu(screenMenu, { screenMenu = false }) {
            DropdownMenuItem(text = { Text("Todas") }, onClick = { screenMenu = false; onQuery(q.copy(seqRange = null)) })
            screens.forEach { s ->
                DropdownMenuItem(text = { Text(s.name) }, onClick = { screenMenu = false; onQuery(q.copy(seqRange = s.startSeq..(s.endSeq ?: Long.MAX_VALUE))) })
            }
        }
        if (status != null) Text(status, fontSize = 11.sp, modifier = Modifier.padding(start = 8.dp), color = if (status.startsWith("No se pudo")) MaterialTheme.colorScheme.error else Color.Unspecified)
        if (busy) TextButton(onClick = onCancel) { Text("Cancelar") }
    }
}

/** Línea de estado de la búsqueda (null = nada que decir). [total] = eventos de la sesión, para el avance. */
internal fun searchStatus(st: com.lordmacu.inspector.store.SearchState, busy: Boolean, paused: Boolean, total: Long): String? = when {
    st.error != null -> st.error
    busy -> "Buscando… revisados ${st.scannedUpTo} de $total"
    st.capped -> "Primeros ${st.rows.size} resultados: afina la búsqueda"
    paused -> "Búsqueda detenida en #${st.scannedUpTo}"
    st.done && st.rows.isEmpty() -> "Sin resultados"
    st.done -> "Fin de los resultados"
    else -> null
}
