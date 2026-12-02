package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.IvState
import com.lordmacu.inspector.intervene.NetRuleSpec

@Composable
internal fun NetRulesView(
    repo: InterventionRepo, st: IvState, hits: Map<Int, Int>, urls: () -> List<String>,
    draft: IvDraft.Net?, onDraftUsed: () -> Unit, act: IvActor,
) {
    var editing by remember { mutableStateOf(false) }   // false = lista; true = editor (en blanco o con [initial])
    var initial by remember { mutableStateOf<NetRuleSpec?>(null) }
    LaunchedEffect(draft) { draft?.let { initial = it.spec; editing = true; onDraftUsed() } }
    if (editing) {
        ResponseEditor(initial, urls, { spec -> act.run { repo.addNetRule(spec); editing = false } }, { editing = false }, act.busy)
        return
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        Text("Una regla de red contesta con tu respuesta a las peticiones que coincidan, sin que el servidor la vea. Para partir de una real, abre su detalle en Red y toca «Modificar esta respuesta».", fontSize = 11.sp, color = Color.Gray)
        Text("HTTP/2 se modifica forzando HTTP/1.1 en conexiones nuevas. Las conexiones NIO no se pueden modificar.", fontSize = 11.sp, color = Color.Gray)
        if (st.netRules.isEmpty()) Text("Sin reglas de red.", fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        st.netRules.entries.sortedBy { it.key }.take(IV_LIST_MAX).forEach { (id, r) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(netRuleRow(id, r, hits[id] ?: 0), fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { act.run { repo.removeNetRule(id) } }) { Text("Quitar") }
            }
        }
        if (st.netRules.size > IV_LIST_MAX) Text("… y ${st.netRules.size - IV_LIST_MAX} más", fontSize = 11.sp, color = Color.Gray)
        Button(onClick = { initial = null; editing = true }) { Text("Nueva regla de red") }
    }
}
