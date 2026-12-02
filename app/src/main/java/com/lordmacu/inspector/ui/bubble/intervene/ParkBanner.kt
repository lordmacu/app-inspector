package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.intervene.InterventionRepo
import com.lordmacu.inspector.intervene.ParkState
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.IvLocal
import kotlinx.coroutines.delay

private val Alert = Color(0xFFB71C1C)
private const val FRAMES_MAX = 30
private const val LOCALS_MAX = 60

/**
 * Aviso de pausa, encima de todas las pestañas: un hilo detenido bloquea la app hasta que lo continúes o se agote el tiempo.
 * [mainBlocked] = el agente avisó (IV_EVENT 5) que el hilo principal espera a un hilo en pausa.
 */
@Composable
internal fun ParkBanner(
    parked: List<ParkState>, repo: InterventionRepo, names: NameResolver, pid: Int, mainBlocked: Boolean, act: IvActor,
    onOpenObject: (handle: Long, label: String) -> Unit,
) {
    val now by produceState(System.currentTimeMillis()) { while (true) { value = System.currentTimeMillis(); delay(1000) } }
    Column(
        Modifier.fillMaxWidth().heightIn(max = 300.dp).padding(vertical = 4.dp).background(Alert, RoundedCornerShape(8.dp)).padding(8.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        if (parked.size > 1) {
            Button(onClick = { act.run { repo.resume(-1) } }, colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Alert)) {
                Text("Continuar todo (${parked.size} hilos)")
            }
        }
        parked.sortedBy { it.parkId }.forEach { p -> ParkCard(p, repo, names, pid, now, act, onOpenObject) }
        if (mainBlocked) {
            Text("El hilo principal espera a un hilo en pausa: la app no responde hasta que lo continúes.", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        act.message?.let { Text(it, color = Color(0xFFFFE082), fontSize = 12.sp) }
    }
}

@Composable
private fun ParkCard(p: ParkState, repo: InterventionRepo, names: NameResolver, pid: Int, now: Long, act: IvActor, onOpenObject: (Long, String) -> Unit) {
    var vars by remember(p.parkId) { mutableStateOf(false) }
    var depth by remember(p.parkId) { mutableStateOf(0) }
    var locals by remember(p.parkId) { mutableStateOf(p.locals) }
    Column(Modifier.padding(vertical = 4.dp)) {
        Text("⏸ " + bannerText(p, names, now), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        mainAnrWarning(p, pid)?.let { Text(it, color = Color(0xFFFFE082), fontSize = 12.sp) }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            fun go(mode: Int) = act.run { repo.resume(p.parkId, mode) }
            val c = ButtonDefaults.textButtonColors(contentColor = Color.White)
            TextButton(onClick = { go(0) }, colors = c) { Text("Continuar", fontWeight = FontWeight.Bold) }
            TextButton(onClick = { go(2) }, colors = c) { Text("Paso por encima") }
            TextButton(onClick = { go(1) }, colors = c) { Text("Entrar") }
            TextButton(onClick = { go(3) }, colors = c) { Text("Salir") }
            TextButton(onClick = { vars = !vars }, colors = c) { Text(if (vars) "Ocultar variables" else "Variables") }
        }
        if (vars) {
            Text("Marcos (toca uno para ver sus variables):", color = Color.White, fontSize = 11.sp)
            p.frames.take(FRAMES_MAX).forEachIndexed { i, f ->
                Text(
                    (if (i == depth) "▶ " else "  ") + methodLabel(f.cls, f.method, names) + if (f.line >= 0) ":${f.line}" else "",
                    color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).clickable {
                        depth = i
                        if (i == 0) locals = p.locals else act.run { locals = repo.frame(p.parkId, i) }
                    }.padding(vertical = 6.dp),
                )
            }
            if (locals.isEmpty()) Text("Sin variables en este marco (o el método no tiene información de depuración).", color = Color.White, fontSize = 11.sp)
            locals.take(LOCALS_MAX).forEach { l -> LocalRow(p, depth, l, repo, act, onOpenObject) { if (depth == 0) locals = p.locals else act.run { locals = repo.frame(p.parkId, depth) } } }
        }
    }
}

@Composable
private fun LocalRow(p: ParkState, depth: Int, l: IvLocal, repo: InterventionRepo, act: IvActor, onOpenObject: (Long, String) -> Unit, refresh: () -> Unit) {
    var edit by remember(p.parkId, depth, l.slot) { mutableStateOf(false) }
    var text by remember(p.parkId, depth, l.slot) { mutableStateOf("") }
    Column(Modifier.padding(vertical = 2.dp)) {
        Row {
            Text(localLine(l), color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f).clickable { edit = !edit })
            if (l.handle != 0L) TextButton(onClick = { onOpenObject(l.handle, l.name.ifEmpty { "v${l.slot}" }) }) { Text("Ver objeto", color = Color.White, fontSize = 11.sp) }
        }
        if (edit) {
            Row {
                androidx.compose.material3.OutlinedTextField(
                    text, { text = it }, singleLine = true, modifier = Modifier.weight(1f),
                    label = { Text("Nuevo valor de ${l.name.ifEmpty { "v${l.slot}" }} (${l.sig})", fontSize = 11.sp) },
                    isError = valueError(text, l.sig) != null,
                    supportingText = valueError(text, l.sig)?.let { { Text(it, fontSize = 11.sp) } },
                )
                TextButton(
                    enabled = text.isNotBlank() && valueError(text, l.sig) == null && !act.busy,
                    onClick = { act.run { repo.setLocal(p.parkId, depth, l.slot, parseValueText(text, l.sig)); refresh(); edit = false } },
                ) { Text("Cambiar", color = Color.White) }
            }
        }
    }
}
