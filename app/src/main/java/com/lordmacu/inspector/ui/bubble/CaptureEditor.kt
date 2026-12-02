package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.capture.CaptureConfig

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit, hint: String) {
    OutlinedTextField(
        value = value, onValueChange = onChange, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(label, fontSize = 11.sp) }, placeholder = { Text(hint, fontSize = 12.sp) },
        textStyle = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace),
    )
}

/**
 * Editor de una captura: clase y método con nombre real, sobrecarga opcional, qué copiar, profundidad 1–8 y ritmo.
 * [classHints] = clases del último histograma (autocompletan la clase). [onSave] recibe la configuración ya corregida a rangos.
 */
@Composable
internal fun CaptureEditor(initial: CaptureConfig, classHints: List<String>, onSave: (CaptureConfig) -> Unit, onCancel: () -> Unit) {
    var cls by remember(initial) { mutableStateOf(initial.realClass) }
    var method by remember(initial) { mutableStateOf(initial.realMethod) }
    var sig by remember(initial) { mutableStateOf(initial.realSig ?: "") }
    var copyThis by remember(initial) { mutableStateOf(initial.copyThis) }
    var copyArgs by remember(initial) { mutableStateOf(initial.copyArgs) }
    var copyRet by remember(initial) { mutableStateOf(initial.copyRet) }
    var depth by remember(initial) { mutableStateOf(initial.depth) }
    var rate by remember(initial) { mutableStateOf(initial.perSec) }
    val cfg = initial.copy(
        realClass = cls.trim(), realMethod = method.trim(), realSig = sig.trim().ifEmpty { null },
        copyThis = copyThis, copyArgs = copyArgs, copyRet = copyRet, depth = depth, perSec = rate, burst = rate,
    ).clamped()
    val error = cfg.error()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Capturar objetos de un método", fontSize = 13.sp)
        Text("Guarda una copia de this, los argumentos y el retorno cada vez que se llama, para ver valores que pasan rápido.", fontSize = 11.sp, color = Color.Gray)
        Field("Clase (nombre real)", cls, { cls = it }, "com.miapp.Sesion")
        if (cls.length >= 2) classHints.filter { it.contains(cls, ignoreCase = true) && it != cls }.take(3).forEach { h ->
            ClickRow(h, { cls = h }, 11)
        }
        Field("Método (nombre real)", method, { method = it }, "iniciar")
        Field("Sobrecarga (opcional, descriptor)", sig, { sig = it }, "(Ljava/lang/String;)V — vacío = todas")
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Copiar:", fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
            Checkbox(copyThis, { copyThis = it }); Text("this", fontSize = 12.sp)
            Checkbox(copyArgs, { copyArgs = it }); Text("argumentos", fontSize = 12.sp)
            Checkbox(copyRet, { copyRet = it }); Text("retorno", fontSize = 12.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Profundidad: $depth", fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
            TextButton(onClick = { depth = (depth - 1).coerceAtLeast(1) }, enabled = depth > 1) { Text("−") }
            TextButton(onClick = { depth = (depth + 1).coerceAtMost(8) }, enabled = depth < 8) { Text("+") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Ritmo máx.:", fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp, end = 4.dp))
            listOf(10, 100, 1000).forEach { r -> FilterChip(rate == r, { rate = r }, { Text("$r/s", fontSize = 12.sp) }, Modifier.padding(end = 4.dp)) }
        }
        Text("Se aplica al relanzar o reconectar la app.", fontSize = 11.sp, color = Color.Gray)
        error?.takeIf { cls.isNotBlank() || method.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        Row {
            Button(enabled = error == null, onClick = { onSave(cfg) }) { Text("Guardar") }
            TextButton(onClick = onCancel) { Text("Cancelar") }
        }
    }
}
