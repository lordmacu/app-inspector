package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import com.lordmacu.inspector.intervene.NetRuleSpec
import com.lordmacu.inspector.intervene.UrlPattern
import com.lordmacu.inspector.ui.bubble.NetFormat

private const val EDIT_BODY_MAX = 64 * 1024

/** "Nombre: valor" por línea → pares; una línea sin ':' es un error. */
internal fun parseHeaderLines(text: String): List<Pair<String, String>> = text.lines().filter { it.isNotBlank() }.map { l ->
    val i = l.indexOf(':')
    require(i > 0) { "La cabecera «${l.take(40)}» debe ser «Nombre: valor»" }
    l.substring(0, i).trim() to l.substring(i + 1).trim()
}

/** Cuántas de [urls] casan con [pattern] (con el mismo `UrlPattern` del agente) y hasta 3 ejemplos. */
internal fun patternTest(pattern: String, urls: List<String>): Pair<Int, List<String>> {
    val hit = urls.filter { UrlPattern.matches(pattern, it) }
    return hit.size to hit.take(3)
}

/**
 * Editor de la respuesta falsa: estado, cabeceras y cuerpo (con formateo de JSON) + "Probar patrón" contra [urls] (las
 * peticiones de la sesión). [initial] prellena desde una respuesta real de la lista Red.
 */
@Composable
internal fun ResponseEditor(initial: NetRuleSpec?, urls: () -> List<String>, onSave: (NetRuleSpec) -> Unit, onCancel: () -> Unit, busy: Boolean) {
    val bodyText = remember(initial) { initial?.body?.takeIf { it.size <= EDIT_BODY_MAX }?.toString(Charsets.UTF_8) ?: "" }
    val tooBig = initial != null && initial.body.size > EDIT_BODY_MAX
    var method by remember(initial) { mutableStateOf(initial?.method ?: "") }
    var pattern by remember(initial) { mutableStateOf(initial?.pattern ?: "") }
    var status by remember(initial) { mutableStateOf((initial?.status ?: 200).toString()) }
    var headers by remember(initial) { mutableStateOf(initial?.headers?.joinToString("\n") { it.first + ": " + it.second } ?: "Content-Type: application/json") }
    var body by remember(initial) { mutableStateOf(bodyText) }
    var once by remember(initial) { mutableStateOf(initial?.once ?: false) }
    var tested by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    val st = status.trim().toIntOrNull()
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        Text("Respuesta falsa", fontSize = 13.sp)
        Text("HTTP/2 se modifica forzando HTTP/1.1 en conexiones nuevas. Las conexiones NIO no se pueden modificar.", fontSize = 11.sp, color = Color.Gray)
        if (tooBig) Text("El cuerpo real pesa más de 64 KiB y no se carga aquí: escribe el cuerpo nuevo.", fontSize = 11.sp, color = MaterialColors.warn)
        IvField(method, { method = it }, "Método (vacío = cualquiera)")
        IvField(pattern, { pattern = it; tested = null }, "Patrón de URL (* y ? como comodines)", error = if (pattern.isBlank()) "Obligatorio" else null)
        IvField(status, { status = it }, "Estado HTTP", error = if (st == null || st !in 100..599) "Entre 100 y 599" else null)
        IvField(headers, { headers = it }, "Cabeceras (una por línea: Nombre: valor)", singleLine = false, minLines = 2)
        IvField(body, { body = it }, "Cuerpo", singleLine = false, minLines = 3)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { NetFormat.prettyJson(body)?.let { body = it } ?: run { err = "El cuerpo no es un JSON válido" } }) { Text("Formatear JSON") }
            TextButton(enabled = pattern.isNotBlank(), onClick = {
                val u = urls()
                val (n, ex) = patternTest(pattern, u)
                tested = "Coincide con $n de ${u.size} peticiones de la sesión" + if (ex.isEmpty()) "" else ":\n" + ex.joinToString("\n")
            }) { Text("Probar patrón") }
            Checkbox(once, { once = it }); Text("una vez", fontSize = 12.sp)
        }
        tested?.let { Text(it, fontSize = 11.sp) }
        err?.let { Text(it, fontSize = 11.sp, color = Color(0xFFEF5350)) }
        Row {
            Button(
                enabled = pattern.isNotBlank() && st != null && st in 100..599 && !busy,
                onClick = {
                    err = null
                    try { onSave(NetRuleSpec(method.trim(), pattern.trim(), st!!, parseHeaderLines(headers), body.toByteArray(Charsets.UTF_8), once)) }
                    catch (e: IllegalArgumentException) { err = e.message }
                },
            ) { Text("Aplicar regla") }
            TextButton(onClick = onCancel) { Text("Cancelar") }
        }
    }
}

private object MaterialColors { val warn = Color(0xFFFFB74D) }
