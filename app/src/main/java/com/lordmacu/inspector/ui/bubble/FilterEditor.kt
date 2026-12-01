package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.wire.Presets
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first

/** Un prefijo por línea, con puntos (`com.foo.`); se aceptan barras y se pasan a puntos. */
internal fun parsePrefixes(text: String): List<String> =
    text.lines().map { it.trim().replace('/', '.') }.filter { it.isNotEmpty() }.distinct()

/** Editor de filtros include/exclude de la app; "Aplicar" guarda y los envía al agente sin reiniciar la app. */
@Composable
fun FilterEditor(ctrl: BubbleController, pkg: String) {
    var include by remember(pkg) { mutableStateOf("") }
    var exclude by remember(pkg) { mutableStateOf("") }
    var loaded by remember(pkg) { mutableStateOf(false) }
    // Un error de DataStore aquí no debe propagarse por la corrutina de Compose y tumbar el proceso.
    val muted by remember(pkg) { ctrl.muted(pkg).catch { emit(emptySet()) } }.collectAsState(emptySet())
    LaunchedEffect(pkg) {
        val f = ctrl.filters(pkg).catch { emit(FilterSet.APP_PRESET) }.first()
        include = f.include.joinToString("\n")
        exclude = f.exclude.joinToString("\n")
        loaded = true
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Un prefijo por línea, con puntos (ej. com.miapp.red.)", fontSize = 11.sp, color = Color.Gray)
        OutlinedTextField(
            value = include, onValueChange = { include = it }, enabled = loaded,
            label = { Text("Incluir (vacío = todo)") },
            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
        )
        OutlinedTextField(
            value = exclude, onValueChange = { exclude = it }, enabled = loaded,
            label = { Text("Excluir") },
            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = loaded,
                onClick = { ctrl.saveFilters(pkg, FilterSet(parsePrefixes(include), parsePrefixes(exclude))) },
            ) { Text("Aplicar") }
            TextButton(onClick = { exclude = Presets.APP_EXCLUDE.joinToString("\n") }) { Text("Preset app") }
        }
        if (muted.isNotEmpty()) {
            Text("Silenciados en esta versión:", fontSize = 12.sp)
            Text(muted.sorted().joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color.Gray)
        }
    }
}
