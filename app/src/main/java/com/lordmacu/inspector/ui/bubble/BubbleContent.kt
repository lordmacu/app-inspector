package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.ui.liveStatusText
import androidx.compose.runtime.LaunchedEffect
import com.lordmacu.inspector.intervene.HttpResponseBuilder
import com.lordmacu.inspector.net.HttpExchange
import com.lordmacu.inspector.ui.bubble.intervene.IvDraft
import com.lordmacu.inspector.ui.bubble.intervene.indicatorText

private val RecRed = Color(0xFFE53935)
private val PausedGray = Color(0xFF9E9E9E)

private fun LiveSession?.isActive() = this != null && (state == SessionState.STARTING || state == SessionState.RECORDING)

/** Pestañas del panel, en el orden en que se muestran. */
internal enum class BubbleTab(val label: String) {
    TRAZA("Traza"), RED("Red"), EVENTOS("Eventos"), PANTALLAS("Pantallas"), INTERFAZ("Interfaz"), FILTROS("Filtros"), MEMORIA("Memoria"), INTERVENIR("Intervenir"),
}

/** Burbuja: punto rojo = capturando, gris = pausado/sin sesión; insignia con los descartes si > 0. */
@Composable
fun BubbleDot(ctrl: BubbleController) {
    val pkg by ctrl.current.collectAsState()
    val live by ctrl.live.collectAsState()
    val s = pkg?.let { live[it] }
    val recording = s?.state == SessionState.RECORDING && s.capturing
    val iv by remember(pkg) { pkg?.let { ctrl.ivState(it) } ?: kotlinx.coroutines.flow.flowOf(null) }.collectAsState(null)
    val parkedNow = iv?.parked?.size ?: 0
    // Un hilo en pausa bloquea la app: el aviso no puede quedar escondido con el panel cerrado.
    LaunchedEffect(parkedNow) { if (parkedNow > 0) ctrl.openPanelIfClosed() }
    Box(Modifier.size(BubbleController.BUBBLE_DP.dp)) {
        Box(
            Modifier
                .padding(4.dp)
                .fillMaxSize()
                .background(Color(0xE6202124), CircleShape)
                .border(2.dp, if (s.isActive()) Color.White else PausedGray, CircleShape)
                .clickable { ctrl.togglePanel() },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(18.dp).background(if (recording) RecRed else PausedGray, CircleShape))
        }
        if (s?.notice != null) {
            // Marca del freno automático.
            Text(
                "!",
                color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .background(Color(0xFFFFC107), CircleShape)
                    .padding(horizontal = 5.dp),
            )
        }
        iv?.let { st ->
            indicatorText(st)?.let {
                // Intervención activa: color de aviso (rojo si hay un hilo detenido) y contador de reglas + puntos.
                val n = st.rules.size + st.netRules.size + st.breakpoints.size
                Text(
                    if (parkedNow > 0) "⏸ $parkedNow" else "⚡$n",
                    color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .semantics { contentDescription = it }
                        .background(if (parkedNow > 0) Color(0xFFFF5252) else Color(0xFFFFC107), RoundedCornerShape(6.dp))
                        .padding(horizontal = 3.dp),
                )
            }
        }
        val dropped = s?.dropped ?: 0
        if (dropped > 0) {
            Text(
                if (dropped > 999) "999+" else "$dropped",
                color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .background(Color(0xFFFF6F00), RoundedCornerShape(6.dp))
                    .padding(horizontal = 3.dp),
            )
        }
    }
}

/** Contenido del panel: relanzar si no hay sesión viva; si la hay, Traza o Filtros. */
@Composable
fun PanelContent(ctrl: BubbleController) {
    val pkg by ctrl.current.collectAsState()
    val live by ctrl.live.collectAsState()
    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            val p = pkg ?: return@Surface
            val s = live[p]
            var tab by remember(p) { mutableStateOf(ctrl.pendingTab.also { ctrl.pendingTab = null } ?: BubbleTab.TRAZA) }
            var traceFilter by remember(p) { mutableStateOf<TraceFilter?>(null) }
            var follow by remember(p) { mutableStateOf<Follow?>(null) }
            var ivDraft by remember(p) { mutableStateOf<IvDraft?>(null) }
            val ivOn by remember(p) { ctrl.interveneAllowed(p) }.collectAsState(false)
            var captureDraft by remember(p) { mutableStateOf<com.lordmacu.inspector.capture.CaptureConfig?>(null) }
            Column(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p, fontFamily = FontFamily.Monospace, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        liveStatusText(s)?.let {
                            Text(
                                it, fontSize = 11.sp, maxLines = 2,
                                color = if (s?.state == SessionState.FAILED || s?.state == SessionState.DISCONNECTED) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    PausedGray
                                },
                            )
                        }
                    }
                    TextButton(onClick = { ctrl.closePanel() }) { Text("Cerrar") }
                }
                if (s?.state == SessionState.RECORDING) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        BubbleTab.entries.forEach { t ->
                            TextButton(
                                onClick = { tab = t; follow = null }, enabled = tab != t,
                                modifier = Modifier.semantics { contentDescription = if (tab == t) "Pestaña ${t.label}, abierta" else "Abrir la pestaña ${t.label}" },
                            ) { Text(t.label) }
                        }
                    }
                }
                s?.notice?.let { msg ->
                    Text(
                        msg,
                        color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .background(Color(0xFFFFC107), RoundedCornerShape(6.dp))
                            .padding(8.dp),
                    )
                }
                if (s?.state == SessionState.RECORDING) IvBanner(ctrl, p, s) { handle, label ->
                    ctrl.memoryState(p, s.sessionId).openObject(ObjReq.Handle(handle, label)); tab = BubbleTab.MEMORIA; follow = null
                }
                when {
                    s == null || s.state == SessionState.ENDED || s.state == SessionState.FAILED ||
                        s.state == SessionState.DISCONNECTED -> RelaunchView(ctrl, p, s)
                    s.state == SessionState.STARTING || s.sessionId == 0L -> Starting()
                    follow != null -> ObjectPanel(ctrl, p, s.sessionId, follow!!, onOpenTrace = { f -> traceFilter = f; tab = BubbleTab.TRAZA; follow = null }) { follow = null }
                    tab == BubbleTab.FILTROS -> FilterEditor(ctrl, p)
                    tab == BubbleTab.INTERVENIR -> InterventionPanel(ctrl, p, s, ivDraft, { ivDraft = null }, { tab = BubbleTab.RED }, { tab = BubbleTab.TRAZA })
                    tab == BubbleTab.MEMORIA -> MemoryPanel(ctrl, p, s, captureDraft) { captureDraft = null }
                    tab == BubbleTab.PANTALLAS -> ScreensPanel(ctrl, p, s) { f -> traceFilter = f; tab = BubbleTab.TRAZA }
                    tab == BubbleTab.INTERFAZ -> InterfacePanel(ctrl, p, s) { follow = it }
                    tab == BubbleTab.RED || tab == BubbleTab.EVENTOS -> {
                        val r by produceState<Result<BubbleController.SessionFeeds>?>(null, p, s.sessionId) {
                            value = ctrl.feedsResult(p, s.sessionId)
                        }
                        val res = r
                        val names = rememberNames(ctrl, p, s.sessionId)
                        when {
                            res == null -> Starting()
                            res.isFailure -> Text(
                                res.exceptionOrNull()?.message ?: "No se pudo abrir la base de sesiones.",
                                color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp),
                            )
                            tab == BubbleTab.RED -> NetPanel(res.getOrThrow().net, s.hookDropped, s.nativeLibs, onModify = if (ivOn) { e ->
                                (e.item as? HttpExchange)?.let { x -> runCatching { HttpResponseBuilder.fromExchange(x) }.getOrNull() }?.let { spec ->
                                    ivDraft = IvDraft.Net(spec); tab = BubbleTab.INTERVENIR
                                }
                            } else null)
                            else -> EventsPanel(res.getOrThrow().events, names) { follow = it }
                        }
                    }
                    else -> TracePanel(ctrl, p, s, traceFilter, { traceFilter = null }, { follow = it }, onIntervene = if (ivOn) { d -> ivDraft = d; tab = BubbleTab.INTERVENIR } else null) { captureDraft = it; tab = BubbleTab.MEMORIA }
                }
            }
        }
    }
}

@Composable
private fun RelaunchView(ctrl: BubbleController, pkg: String, s: LiveSession?) {
    var fromStart by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            when (s?.state) {
                SessionState.FAILED -> "La última sesión falló:"
                SessionState.DISCONNECTED -> "Se perdió la conexión con el agente, pero la app sigue viva:"
                SessionState.ENDED -> "La sesión anterior terminó. Esta app no tiene sesión viva."
                else -> "Esta app no se lanzó con el inspector."
            },
        )
        if (s?.state == SessionState.FAILED || s?.state == SessionState.DISCONNECTED) {
            Text(s.error ?: "error desconocido", color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        if (s?.state == SessionState.DISCONNECTED) {
            // Sin relanzar: misma app, mismo pid; la captura vuelve apagada.
            Button(onClick = { ctrl.reconnect(pkg) }) { Text("Reconectar") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { ctrl.relaunch(pkg, fromStart) }) { Text("Relanzar con inspector") }
            Spacer(Modifier.width(8.dp))
            Checkbox(checked = fromStart, onCheckedChange = { fromStart = it })
            Text("desde el arranque", fontSize = 13.sp)
        }
    }
}

@Composable
private fun Starting() {
    Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text("Conectando con el agente…")
    }
}
