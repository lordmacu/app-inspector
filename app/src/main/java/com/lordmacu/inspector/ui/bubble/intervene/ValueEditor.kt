package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.intervene.ConditionText

/** Campo de texto compacto con error en vivo. */
@Composable
internal fun IvField(
    value: String, onValue: (String) -> Unit, label: String, modifier: Modifier = Modifier.fillMaxWidth(),
    error: String? = null, singleLine: Boolean = true, mono: Boolean = true, minLines: Int = 1,
) {
    OutlinedTextField(
        value = value, onValueChange = onValue, label = { Text(label, fontSize = 11.sp) }, singleLine = singleLine, minLines = minLines,
        isError = error != null, modifier = modifier.padding(vertical = 2.dp),
        textStyle = TextStyle(fontSize = 13.sp, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default),
        supportingText = error?.let { { Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error) } },
    )
}

/** Valor a poner: el texto se valida en vivo contra [type] (firma o `null` = se deduce de lo escrito). */
@Composable
internal fun ValueEditor(text: String, onText: (String) -> Unit, type: String?, label: String = "Valor") =
    IvField(text, onText, label + (type?.let { " (tipo $it)" } ?: "") + " — 99, \"texto\", true, null o #objeto", error = valueError(text, type))

/** Condición opcional (misma gramática que el agente: `ConditionText`). */
@Composable
internal fun CondField(cond: String, onCond: (String) -> Unit) =
    IvField(cond, onCond, "Condición (opcional, p. ej. arg0 == 5)", error = if (cond.isNotEmpty() && !ConditionText.isValid(cond)) "La condición no es válida" else null)
