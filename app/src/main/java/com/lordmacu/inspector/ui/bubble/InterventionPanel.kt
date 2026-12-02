package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.bubble.intervene.BreakpointsView
import com.lordmacu.inspector.ui.bubble.intervene.IvActor
import com.lordmacu.inspector.ui.bubble.intervene.IvDraft
import com.lordmacu.inspector.ui.bubble.intervene.IvLogView
import com.lordmacu.inspector.ui.bubble.intervene.NetRulesView
import com.lordmacu.inspector.ui.bubble.intervene.RulesView
import com.lordmacu.inspector.ui.bubble.intervene.indicatorText

private enum class IvSub(val label: String) { PUNTOS("Puntos"), REGLAS("Reglas"), RED("Red"), REGISTRO("Registro") }

private val Warn = Color(0xFFFFC107)

/** Texto de la advertencia que acompaña al permiso (también lo usa la pantalla Apps). */
internal const val INTERVENE_WARNING =
    "Intervenir puede cambiar el comportamiento de la app: los puntos de parada la congelan, las reglas alteran valores y las " +
        "respuestas de red que ve. Úsalo solo en apps tuyas o de prueba. Aplica al relanzar la app."

/** Pestaña Intervenir: permiso, "Deshacer todo" siempre a mano, y Puntos · Reglas · Red · Registro. */
@Composable
internal fun InterventionPanel(
    ctrl: BubbleController, pkg: String, live: LiveSession, draft: IvDraft?, onDraftUsed: () -> Unit,
    onGoNet: () -> Unit, onGoTrace: () -> Unit,
) {
    val allowed by remember(pkg) { ctrl.interveneAllowed(pkg) }.collectAsState(false)
    val st by remember(pkg, live.sessionId) { ctrl.ivState(pkg) }.collectAsState(null)
    val repo = remember(pkg, live.sessionId, st != null) { ctrl.interventions(pkg) }
    val scope = rememberCoroutineScope()
    val act = remember { IvActor(scope) }
    var sub by remember { mutableStateOf(IvSub.PUNTOS) }
    LaunchedEffect(draft) { sub = when (draft) { is IvDraft.Bp -> IvSub.PUNTOS; is IvDraft.Rule -> IvSub.REGLAS; is IvDraft.Net -> IvSub.RED; null -> sub } }
    val names = rememberNames(ctrl, pkg, live.sessionId)
    val feed = remember(pkg, live.sessionId) { ctrl.ivLogFeed(pkg, live.sessionId) }
    // El registro también alimenta los contadores de las reglas: sondea mientras la pestaña esté abierta.
    LaunchedEffect(feed) { feed.run() }
    val hits by feed.hits.collectAsState()
    val cur = st
    Column(Modifier.fillMaxSize()) {
        // padding final: la burbuja flotante queda sobre el borde derecho del panel.
        Row(Modifier.padding(end = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = allowed, onCheckedChange = { ctrl.setIntervene(pkg, it) },
                modifier = Modifier.semantics { contentDescription = "Permitir intervenir en esta app" },
            )
            Text("  Permitir intervenir", fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            // Siempre disponible, también con el permiso apagado: es la salida.
            Button(
                onClick = { act.run { repo?.undoAll() } }, enabled = repo != null && !act.busy,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C), contentColor = Color.White),
            ) { Text("Deshacer todo") }
        }
        if (!allowed) {
            Text(
                INTERVENE_WARNING, fontSize = 12.sp, color = Color.Black,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).background(Warn, RoundedCornerShape(6.dp)).padding(8.dp),
            )
            Text("Mientras esté apagado no se manda ninguna regla al agente.", fontSize = 12.sp, color = Color.Gray)
            return@Column
        }
        if (cur?.pendingRelaunch == true || repo == null) {
            Text(
                "Para intervenir hay que relanzar la app con el inspector: el agente se arma con el permiso al arrancar.",
                fontSize = 12.sp, color = Color.Black,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).background(Warn, RoundedCornerShape(6.dp)).padding(8.dp),
            )
            Button(onClick = { ctrl.relaunch(pkg, false) }) { Text("Relanzar con inspector") }
            return@Column
        }
        cur?.let { s -> indicatorText(s)?.let { Text(it, fontSize = 12.sp, color = Warn, fontWeight = FontWeight.Bold) } }
        act.message?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 2.dp)) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IvSub.entries.forEach { t ->
                FilterChip(
                    selected = sub == t, onClick = { sub = t }, label = { Text(t.label, fontSize = 13.sp) },
                    modifier = Modifier.semantics { contentDescription = if (sub == t) "Intervenir: ${t.label}, abierta" else "Intervenir: abrir ${t.label}" },
                )
            }
        }
        val s = cur ?: return@Column
        Column(Modifier.weight(1f).fillMaxWidth()) {
            when (sub) {
                IvSub.PUNTOS -> BreakpointsView(ctrl, pkg, live.sessionId, repo, s, names, draft as? IvDraft.Bp, onDraftUsed, act)
                IvSub.REGLAS -> RulesView(ctrl, pkg, live.sessionId, repo, s, names, hits, draft as? IvDraft.Rule, onDraftUsed, act)
                IvSub.RED -> NetRulesView(repo, s, hits, { sessionUrls(ctrl, pkg, live.sessionId) }, draft as? IvDraft.Net, onDraftUsed, act)
                IvSub.REGISTRO -> IvLogView(feed, names, onGoNet, onGoTrace)
            }
        }
    }
}

/** URLs de las peticiones de la sesión para "Probar patrón" (lo que hay en la lista Red; acotado por su ventana). */
private fun sessionUrls(ctrl: BubbleController, pkg: String, sessionId: Long): List<String> =
    ctrl.netEntries(pkg, sessionId).mapNotNull { (it.item as? HttpExchange)?.url }.distinct().takeLast(500)

/** Aviso de pausa de la sesión (nada si no hay hilos detenidos); va encima de todas las pestañas. */
@Composable
internal fun IvBanner(ctrl: BubbleController, pkg: String, live: LiveSession, onOpenObject: (Long, String) -> Unit) {
    val st by remember(pkg, live.sessionId) { ctrl.ivState(pkg) }.collectAsState(null)
    val parked = st?.parked?.values?.toList().orEmpty()
    val repo = remember(pkg, live.sessionId, st != null) { ctrl.interventions(pkg) }
    if (parked.isEmpty() || repo == null) return
    val scope = rememberCoroutineScope()
    val act = remember { IvActor(scope) }
    val names = rememberNames(ctrl, pkg, live.sessionId)
    val feed = remember(pkg, live.sessionId) { ctrl.ivLogFeed(pkg, live.sessionId) }
    LaunchedEffect(feed) { feed.run() }
    val rows by feed.rows.collectAsState()
    val since = parked.minOf { it.receivedMs }
    com.lordmacu.inspector.ui.bubble.intervene.ParkBanner(
        parked, repo, names, live.pid, rows.any { it.kind == 5 && it.ts >= since }, act, onOpenObject,
    )
}
