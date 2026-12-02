package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.wire.WireValue

@Composable
private fun Opt(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    // Toda la fila conmuta y TalkBack lee la etiqueta junto al estado.
    Row(
        Modifier.heightIn(min = 48.dp).toggleable(value = on, role = Role.Checkbox, onValueChange = onChange).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = on, onCheckedChange = null)
        Text(label, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
    }
}

/** Texto: busca una cadena (o bytes en hex) en todo el heap; cada coincidencia muestra su extracto, su clase y quién la retiene. */
@Composable
internal fun MemoryTextView(env: MemEnv, st: MemoryUiState) {
    val o = st.textOpts
    val busy = st.text.state == MemState.Loading
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = o.pattern, onValueChange = { st.textOpts = o.copy(pattern = it) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(if (o.hex) "Bytes en hex (ej. 6b 6f)" else "Texto a buscar en la memoria", fontSize = 12.sp) },
            textStyle = TextStyle(fontSize = 13.sp, fontFamily = FontFamily.Monospace),
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Opt("Ignorar mayúsculas", o.ignoreCase && !o.hex) { st.textOpts = o.copy(ignoreCase = it) }
            Opt("Hex", o.hex) { st.textOpts = o.copy(hex = it) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Text("Dónde:", fontSize = 12.sp, modifier = Modifier.padding(start = 12.dp))
            Opt("String", o.inString) { st.textOpts = o.copy(inString = it) }
            Opt("char[]", o.inChars) { st.textOpts = o.copy(inChars = it) }
            Opt("byte[]", o.inBytes) { st.textOpts = o.copy(inBytes = it) }
        }
        Notice(pauseNotice(st.textLastPauseNs))
        if (o.hex && o.pattern.isNotBlank() && !o.valid) Notice("Hex inválido: usa pares de dígitos 0-9 y a-f")
        if (o.where == 0) Notice("Elige dónde buscar (String, char[] o byte[])")
        Button(enabled = o.valid && !busy, onClick = {
            val q = o
            st.text.loader.start({ it.isEmpty() }) { env.source.findText(q).also { r -> st.textLastPauseNs = r.pauseNs } }
        }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Buscar") }
        StateView(st.text.state, { st.text.loader.cancel() }, "Sin coincidencias en la memoria de la app") { hits, info ->
            listOfNotNull(info, "hay más: afina la búsqueda".takeIf { hits.size >= MemoryLimits.TEXT_HITS }).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { Notice(it) }
            LazyColumn(Modifier.fillMaxWidth()) {
                itemsIndexed(hits) { _, h ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(excerpt(h), fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
                        val enc = (h.obj.fields.firstOrNull { it.name == "(codificación)" }?.value as? WireValue.Str)?.text
                        ClickRow(
                            typeName(h.obj.classSig, env.names) + "@" + Integer.toHexString(h.obj.hash) + (enc?.let { " ($it)" } ?: ""),
                            { st.openObject(ObjReq.Handle(h.obj.handle, typeName(h.obj.classSig, env.names))) }, 11,
                        )
                        if (h.retainers.isEmpty()) Text("Sin retenedores conocidos", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 16.dp))
                        h.retainers.forEach { r ->
                            val label = "↳ retenido por " + refLine(r, env.names)
                            if (r.handle != 0L) ClickRow(label, { st.openObject(ObjReq.Handle(r.handle, refLine(r, env.names))) }, 11)
                            else Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                        }
                        if (h.retainersPartial) Text("Hay más retenedores: no se mostraron todos", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
}
