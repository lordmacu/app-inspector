package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.lordmacu.inspector.store.SnapshotInfo
import com.lordmacu.inspector.store.SnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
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
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.ui.inspect.UiNode
import com.lordmacu.inspector.ui.inspect.UiSnapshot
import com.lordmacu.inspector.ui.inspect.UiTree

private const val MAX_CHILDREN = 40

/** Línea corta de un nodo: `Button #ir_detalle "Ir a detalle"`. */
internal fun nodeLabel(n: UiNode): String = buildString {
    append(n.cls.substringAfterLast('.').ifEmpty { "?" })
    n.viewId?.takeIf { it.isNotEmpty() }?.let { append(" #").append(it.substringAfterLast('/')) }
    (n.text ?: n.desc)?.takeIf { it.isNotEmpty() }?.let { append(" \"").append(it.take(40)).append('"') }
}

/** Detalle de un nodo, una propiedad por línea. */
internal fun nodeDetail(n: UiNode): List<String> = listOf(
    "Clase: ${n.cls.ifEmpty { "(sin clase)" }}",
    "Id: ${n.viewId?.takeIf { it.isNotEmpty() } ?: "(sin id)"}",
    "Texto: ${n.text?.takeIf { it.isNotEmpty() } ?: "(sin texto)"}",
    "Descripción: ${n.desc?.takeIf { it.isNotEmpty() } ?: "(sin descripción)"}",
    "Límites: ${n.l},${n.t},${n.r},${n.b} (${n.r - n.l}×${n.b - n.t} px)",
    "Banderas: " + listOf(
        if (n.clickable) "tocable" else "no tocable", if (n.enabled) "habilitado" else "deshabilitado",
        if (n.visible) "visible" else "no visible",
    ).joinToString(" · "),
)

/** Pestaña Interfaz: Señalar, detalle del nodo (ancestros tocables e hijos) y los últimos toques. */
@Composable
internal fun InterfacePanel(ctrl: BubbleController, pkg: String, live: LiveSession, onFollow: (Follow) -> Unit = {}) {
    val picked by ctrl.picked.collectAsState()
    val names = rememberNames(ctrl, pkg, live.sessionId)
    val data = rememberUiData(ctrl, pkg, live.sessionId)
    val p = picked?.takeIf { it.pkg == pkg }
    var viewing by remember(pkg) { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    var shotMsg by remember(pkg) { mutableStateOf<String?>(null) }  // antes del return: no se pierde al volver del visor
    var busy by remember(pkg) { mutableStateOf(false) }
    var shots by remember(pkg, live.sessionId) { mutableStateOf(emptyList<SnapshotInfo>()) }
    LaunchedEffect(pkg, live.sessionId, busy) {
        shots = withContext(Dispatchers.IO) { runCatching { SnapshotStore.list(ctrl.storeFor(pkg), live.sessionId) }.getOrDefault(emptyList()) }
    }
    viewing?.let { SnapshotViewer(ctrl, pkg, it) { viewing = null }; return }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Button(onClick = { ctrl.startPointing() }, modifier = Modifier.semantics { contentDescription = "Señalar un elemento de la app" }) {
                Text("Señalar")
            }
            Button(
                enabled = !busy,
                onClick = {
                    busy = true; shotMsg = "Tomando la instantánea…"
                    scope.launch {
                        val res = ctrl.takeSnapshot(pkg, live)
                        shotMsg = res.exceptionOrNull()?.let { (it.message ?: "No se pudo tomar la instantánea.").replaceFirstChar { c -> c.uppercase() } } ?: res.getOrNull()?.note
                        busy = false
                    }
                },
                modifier = Modifier.padding(start = 8.dp).semantics { contentDescription = "Tomar una instantánea de la interfaz con captura de pantalla" },
            ) { Text("Instantánea") }
            if (p?.node != null) TextButton(onClick = { ctrl.clearHighlight() }) { Text("Quitar resalte") }
        }
        Text(
            "Señalar cierra el panel: toca un elemento de la app y vuelve aquí con su detalle. " +
                "Compose: el id solo aparece si la app usa testTagsAsResourceId.",
            fontSize = 11.sp, lineHeight = 13.sp, color = Muted, modifier = Modifier.padding(vertical = 2.dp),
        )
        if (p?.message != null) Text(p.message, color = Amber, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
        val node = p?.node
        val snap = p?.snapshot
        if (node != null && snap != null) NodeDetail(ctrl, snap, node)
        shotMsg?.let { Text(it, color = Amber, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp)) }
        Text(
            "La instantánea guarda el árbol y una captura de la pantalla (puede mostrar datos sensibles) dentro de la sesión; se borra con ella.",
            fontSize = 11.sp, lineHeight = 13.sp, color = Muted,
        )
        if (shots.isNotEmpty()) Section("Instantáneas (${shots.size})")
        shots.asReversed().forEach { sh ->
            Text(
                "#${sh.id} · ${sh.screen?.substringAfterLast('.') ?: "sin pantalla"}",
                fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "Abrir la instantánea") { viewing = sh.id }
                    .heightIn(min = 48.dp).padding(vertical = 5.dp)
                    .semantics { contentDescription = "Instantánea ${sh.id}. Toca para abrirla" },
            )
        }
        Section("Últimos toques")
        TapsList(data, names, onFollow)
    }
}

@Composable
private fun Section(title: String) {
    Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

@Composable
private fun NodeDetail(ctrl: BubbleController, snap: UiSnapshot, node: UiNode) {
    Section("Elemento")
    val eff = remember(snap, node) { effectiveId(snap, node) }
    SelectionContainer {
        Column(Modifier.fillMaxWidth().background(Color(0x22FFFFFF), RoundedCornerShape(6.dp)).padding(6.dp)) {
            (nodeDetail(node) + listOfNotNull(
                // Sin id propio (típico de un Text dentro de un botón): el del ancestro tocable más cercano.
                eff?.takeIf { node.viewId.isNullOrEmpty() }?.let { (id, a) -> "Id efectivo: $id (de ${a.cls.substringAfterLast('.')}, ancestro tocable)" },
            )).forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp) }
        }
    }
    if (snap.truncated) Text("La lectura de la interfaz se cortó por tamaño o tiempo: puede faltar algo.", fontSize = 11.sp, color = Amber)
    val up = remember(snap, node) { UiTree.ancestors(snap, node.id).filter { it.clickable }.asReversed() }
    Section("Ancestros tocables")
    if (up.isEmpty()) Text("Ninguno.", fontSize = 11.sp, color = Muted)
    up.forEach { NodeRow(it) { ctrl.select(it) } }
    val kids = remember(snap, node) { UiTree.children(snap, node.id) }
    Section("Hijos (${kids.size})")
    if (kids.isEmpty()) Text("Ninguno.", fontSize = 11.sp, color = Muted)
    kids.take(MAX_CHILDREN).forEach { NodeRow(it) { ctrl.select(it) } }
    if (kids.size > MAX_CHILDREN) Text("… y ${kids.size - MAX_CHILDREN} más", fontSize = 11.sp, color = Muted)
}

@Composable
private fun NodeRow(n: UiNode, onClick: () -> Unit) {
    val label = nodeLabel(n)
    Text(
        label, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Resaltar y ver el detalle", onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(vertical = 5.dp)
            .semantics { contentDescription = "$label. Tocar para ver su detalle" },
    )
}

@Composable
private fun TapsList(data: UiData?, names: NameResolver, onFollow: (Follow) -> Unit) {
    if (data == null) { Text("Leyendo toques…", fontSize = 11.sp, color = Muted); return }
    val rows = remember(data, names) { correlateTaps(data.taps, data.clicks, data.defs, names).asReversed() }
    if (rows.isEmpty()) Text("Sin toques de Views todavía.", fontSize = 11.sp, color = Muted)
    rows.forEach { t ->
        val m = t.mark
        val what = (if (m.kind == 2) "Clic largo" else "Clic") + " · " + m.cls.substringAfterLast('.').ifEmpty { "?" } +
            (m.text.takeIf { it.isNotEmpty() }?.let { " \"${it.take(40)}\"" } ?: "") +
            (m.viewId.takeIf { it.isNotEmpty() }?.let { " #" + it.substringAfterLast('/') } ?: "")
        Column(Modifier.padding(vertical = 3.dp).semantics(mergeDescendants = true) {}) {
            Text(what, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                (t.listener?.let { "listener $it" } ?: "listener sin identificar") + (t.viewHint?.let { " · $it" } ?: "") +
                    " · " + relativeTime(data.now - m.ts) + (m.bounds.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""),
                fontSize = 11.sp, color = Muted,
            )
            t.view?.let { v -> FollowButtons(listOf(v), names, onFollow) }
        }
    }
    Text(
        "Solo se miden clics de Views. Los toques en Compose no emiten ningún evento utilizable: no aparecen aquí.",
        fontSize = 11.sp, lineHeight = 12.sp, color = Muted, modifier = Modifier.padding(top = 4.dp),
    )
}
