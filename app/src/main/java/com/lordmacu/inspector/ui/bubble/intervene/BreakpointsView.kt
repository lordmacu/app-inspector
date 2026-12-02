package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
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
import com.lordmacu.inspector.intervene.BreakpointSpec
import com.lordmacu.inspector.intervene.ConditionText
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.IvState
import com.lordmacu.inspector.intervene.MethodResolver
import com.lordmacu.inspector.intervene.MethodRow
import com.lordmacu.inspector.intervene.ResolvedMethod
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.bubble.BubbleController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val IV_LIST_MAX = 50

/** `Clase.método` (nombre real o del dex) → clase/nombre/firma del dex, con la lista de métodos de la sesión (IO). */
internal suspend fun resolveMethod(ctrl: BubbleController, pkg: String, sessionId: Long, text: String, sig: String): ResolvedMethod =
    withContext(Dispatchers.IO) {
        val d = ctrl.deobfuscatorFor(pkg, sessionId)
        val seen = ctrl.storeFor(pkg).methods(sessionId).values.map { MethodRow(it.classSig, it.name, it.sig) }
        MethodResolver.resolve(text.trim(), sig.trim().ifEmpty { null }, d, seen)
    }

/** `com.x.Calculo.doble` (real) de un método tal cual lo dio el agente. */
internal fun methodText(classSig: String, method: String, names: NameResolver): String =
    names.cls(classSig) + "." + names.def(com.lordmacu.inspector.wire.AgentMessage.MethodDef(0, classSig, method, "")).name

@Composable
internal fun BreakpointsView(
    ctrl: BubbleController, pkg: String, sessionId: Long, repo: InterventionRepo, st: IvState, names: NameResolver,
    draft: IvDraft.Bp?, onDraftUsed: () -> Unit, act: IvActor,
) {
    var method by remember { mutableStateOf("") }
    var sig by remember { mutableStateOf("") }
    var cond by remember { mutableStateOf("") }
    var seconds by remember { mutableStateOf("") }
    var once by remember { mutableStateOf(false) }
    var mainOnly by remember { mutableStateOf(false) }
    LaunchedEffect(draft) { draft?.let { method = methodText(it.classSig, it.method, names); sig = it.sig; onDraftUsed() } }
    val secs = seconds.trim().toIntOrNull()
    val secsBad = seconds.isNotBlank() && (secs == null || secs !in 1..600)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        Text(
            "Un punto de parada congela el hilo que llega al método hasta que lo continúes; la app queda detenida mientras tanto " +
                "(sigue sola al agotarse el tiempo).",
            fontSize = 11.sp, color = Color.Gray,
        )
        if (st.breakpoints.isEmpty()) Text("Sin puntos de parada.", fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        st.breakpoints.entries.sortedBy { it.key }.take(IV_LIST_MAX).forEach { (id, b) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(bpRow(id, b, names, id in st.bpPending), fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { act.run { repo.removeBreakpoint(id) } }) { Text("Quitar") }
            }
        }
        if (st.breakpoints.size > IV_LIST_MAX) Text("… y ${st.breakpoints.size - IV_LIST_MAX} más", fontSize = 11.sp, color = Color.Gray)
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Text("Nuevo punto de parada", fontSize = 13.sp)
        IvField(method, { method = it }, "Clase.método (p. ej. com.x.Calculo.doble) — o toca un método en la Traza")
        IvField(sig, { sig = it }, "Firma (opcional, p. ej. (I)I)")
        CondField(cond) { cond = it }
        IvField(seconds, { seconds = it }, "Tiempo máximo en segundos (vacío = 20 s en el hilo principal, 120 s en los demás)", error = if (secsBad) "Entre 1 y 600" else null)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(once, { once = it }); Text("una vez", fontSize = 12.sp)
            Checkbox(mainOnly, { mainOnly = it }); Text("solo el hilo principal", fontSize = 12.sp)
        }
        Button(
            enabled = method.isNotBlank() && !secsBad && (cond.isEmpty() || ConditionText.isValid(cond)) && !act.busy,
            onClick = {
                act.run {
                    val r = resolveMethod(ctrl, pkg, sessionId, method, sig)
                    repo.addBreakpoint(BreakpointSpec(r.classSig, r.name, r.sig, -1, once, mainOnly, (secs ?: 0) * 1000, cond))
                    method = ""; sig = ""; cond = ""
                }
            },
        ) { Text("Parar aquí") }
    }
}
