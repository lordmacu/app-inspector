package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.intervene.ConditionText
import com.lordmacu.inspector.intervene.InterventionException
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.IvState
import com.lordmacu.inspector.intervene.ValueRuleSpec
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.BubbleController

@Composable
internal fun RulesView(
    ctrl: BubbleController, pkg: String, sessionId: Long, repo: InterventionRepo, st: IvState, names: NameResolver, hits: Map<Int, Int>,
    draft: IvDraft.Rule?, onDraftUsed: () -> Unit, act: IvActor,
) {
    var method by remember { mutableStateOf("") }
    var sig by remember { mutableStateOf("") }
    var action by remember { mutableStateOf(0) }
    var argText by remember { mutableStateOf("0") }
    var value by remember { mutableStateOf("") }
    var cond by remember { mutableStateOf("") }
    var once by remember { mutableStateOf(false) }
    LaunchedEffect(draft) {
        draft?.let { method = methodText(it.classSig, it.method, names); sig = it.sig; action = it.action; onDraftUsed() }
    }
    val parts = sigParts(sig.trim())
    val arg = argText.trim().toIntOrNull()
    // Tipo del valor según la firma escrita (sin firma se deduce de lo escrito y se revalida al resolver el método).
    val type = parts?.let { if (action == 0) it.second else arg?.let { i -> it.first.getOrNull(i) } }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        Text("Una regla cambia lo que devuelve un método (sin ejecutarlo) o uno de sus argumentos. Cada vez que actúa queda en el Registro.", fontSize = 11.sp, color = Color.Gray)
        if (st.rules.isEmpty()) Text("Sin reglas de valores.", fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        st.rules.entries.sortedBy { it.key }.take(IV_LIST_MAX).forEach { (id, r) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ruleRow(id, r, names, hits[id] ?: 0), fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { act.run { repo.removeRule(id) } }) { Text("Quitar") }
            }
        }
        if (st.rules.size > IV_LIST_MAX) Text("… y ${st.rules.size - IV_LIST_MAX} más", fontSize = 11.sp, color = Color.Gray)
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Text("Nueva regla", fontSize = 13.sp)
        IvField(method, { method = it }, "Clase.método (p. ej. com.x.Calculo.doble) — o toca un método en la Traza")
        IvField(sig, { sig = it }, "Firma (opcional, p. ej. (I)I)")
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilterChip(action == 0, { action = 0 }, { Text("Hacer que devuelva", fontSize = 12.sp) })
            FilterChip(action == 1, { action = 1 }, { Text("Cambiar argumento", fontSize = 12.sp) }, modifier = Modifier.padding(start = 4.dp))
        }
        if (action == 1) IvField(argText, { argText = it }, "Número de argumento (0 = el primero)", error = if (arg == null || arg < 0) "Un número desde 0" else null)
        ValueEditor(value, { value = it }, type, if (action == 0) "Valor que devuelve" else "Nuevo valor del argumento")
        CondField(cond) { cond = it }
        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(once, { once = it }); Text("una vez", fontSize = 12.sp) }
        Button(
            enabled = method.isNotBlank() && value.isNotBlank() && valueError(value, type) == null && (action == 0 || (arg != null && arg >= 0)) &&
                (cond.isEmpty() || ConditionText.isValid(cond)) && !act.busy,
            onClick = {
                act.run {
                    val r = resolveMethod(ctrl, pkg, sessionId, method, sig)
                    val ps = sigParts(r.sig) ?: throw InterventionException("La firma «${r.sig}» no es válida")
                    val t = if (action == 0) ps.second.also { if (it == "V") throw InterventionException("Ese método no devuelve nada (void)") }
                    else ps.first.getOrNull(arg ?: 0) ?: throw InterventionException("Ese método tiene ${ps.first.size} argumentos (0 a ${ps.first.size - 1})")
                    repo.addRule(ValueRuleSpec(r.classSig, r.name, r.sig, action, if (action == 1) arg ?: 0 else 0, parseValueText(value, t), cond, once))
                    method = ""; sig = ""; value = ""; cond = ""
                }
            },
        ) { Text(if (action == 0) "Hacer que devuelva" else "Cambiar el argumento") }
    }
}
