package com.lordmacu.inspector.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.service.SessionState
import com.lordmacu.inspector.store.SessionInfo
import com.lordmacu.inspector.ui.bubble.INTERVENE_WARNING
import com.lordmacu.inspector.ui.bubble.nativeWarning
import com.lordmacu.inspector.wire.NativeLibsJson
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val dateFmt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("es"))

/** Texto del estado de la sesión viva de una app (compartido con la burbuja). */
fun liveStatusText(s: LiveSession?): String? = when (s?.state) {
    null -> null
    SessionState.STARTING -> "Iniciando… (en modo wrap el arranque tarda ~30 s)"
    SessionState.RECORDING ->
        (if (s.capturing) "Traza grabando" else "Traza en pausa") + " · ${s.eventCount} eventos" +
            (if (s.hooks > 0) " · ${s.hooks} ganchos" else "") +
            (if (s.dropped > 0) " · ${s.dropped} descartados" else "") +
            (if (s.unknown > 0) " · ${s.unknown} mensajes desconocidos" else "") +
            (s.notice?.let { "\n$it" } ?: "")
    SessionState.ENDED -> "Sesión cerrada · ${s.eventCount} eventos"
    SessionState.FAILED -> "Falló: ${s.error ?: "error desconocido"}"
    SessionState.DISCONNECTED -> "Desconectado (la app sigue viva): ${s.error ?: "enlace perdido"}"
}

internal const val ALLOW_CALL_LABEL = "Permitir llamar métodos desde la PC/Claude (ejecuta código de la app con tus datos; se aplica al próximo lanzamiento)"
internal const val INTERVENE_LABEL = "Permitir intervenir (puntos de parada, cambiar valores, modificar red)"
internal const val EXC_DEEP_LABEL = "Registrar dónde se atrapan las excepciones (más lento; se aplica al próximo lanzamiento)"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(vm: AppsViewModel) {
    val apps by vm.apps.collectAsState()
    val enabled by vm.enabled.collectAsState()
    val live by vm.live.collectAsState()
    val sessions by vm.sessions.collectAsState()
    val storeErrors by vm.storeErrors.collectAsState()
    val excDeep by vm.excDeep.collectAsState()
    val allowCall by vm.allowCall.collectAsState()
    val interveneOn by vm.interveneOn.collectAsState()
    val daemonOk by vm.daemonOk.collectAsState()
    val overlayOk by vm.overlayGranted.collectAsState()
    val a11yOk by vm.accessibilityOn.collectAsState()
    var query by remember { mutableStateOf("") }
    val fromStart = remember { mutableStateMapOf<String, Boolean>() }
    val mappings by vm.mappings.collectAsState()
    val ctx = LocalContext.current
    // El mapping.txt de R8 no tiene tipo MIME propio: se acepta cualquier archivo y el análisis lo valida.
    var importFor by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pkg = importFor
        importFor = null
        if (uri != null && pkg != null) vm.importMapping(pkg, uri)
    }

    val sessionMessage by vm.sessionMessage.collectAsState()
    val sessionBusy by vm.sessionBusy.collectAsState()
    val exportOnClose by vm.exportOnClose.collectAsState()
    var confirmFor by remember { mutableStateOf<String?>(null) }
    var allowCallFor by remember { mutableStateOf<String?>(null) }
    allowCallFor?.let { pkg ->
        AlertDialog(
            onDismissRequest = { allowCallFor = null },
            title = { Text("Permitir llamar métodos") },
            text = {
                Text(
                    "Si lo activas, desde tu PC (adb) o desde Claude se podrá ejecutar código de " +
                        "${apps.firstOrNull { it.pkg == pkg }?.label ?: pkg} con sus datos y su sesión. " +
                        "Actívalo solo si confías en tu PC. Se aplica al próximo lanzamiento.",
                )
            },
            confirmButton = { TextButton(onClick = { vm.setAllowCall(pkg, true); allowCallFor = null }) { Text("Activar") } },
            dismissButton = { TextButton(onClick = { allowCallFor = null }) { Text("Cancelar") } },
        )
    }
    confirmFor?.let { pkg ->
        val v = mappings[pkg]?.version ?: "?"
        AlertDialog(
            onDismissRequest = { confirmFor = null },
            title = { Text("Importar mapping.txt") },
            text = {
                Text(
                    if (mappings[pkg] == null) "Cargando la versión instalada…"
                    else if (v == "?") "No se pudo leer la versión instalada de la app: no se puede importar."
                    else "Se guardará para la versión $v instalada de ${apps.firstOrNull { it.pkg == pkg }?.label ?: pkg}. " +
                        "Elige el mapping.txt de esa misma versión; con otro los nombres saldrían mal.",
                )
            },
            confirmButton = {
                TextButton(enabled = v != "?" && mappings[pkg] != null, onClick = { confirmFor = null; importFor = pkg; picker.launch(arrayOf("*/*")) }) { Text("Elegir archivo") }
            },
            dismissButton = { TextButton(onClick = { confirmFor = null }) { Text("Cancelar") } },
        )
    }

    Scaffold(topBar = { TopAppBar(title = { Text("App Inspector · Apps") }) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DaemonCard(daemonOk)
                    if (!overlayOk) WarnCard(
                        "Falta el permiso para mostrarse sobre otras apps (burbuja).", "Conceder",
                    ) {
                        ctx.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    if (!a11yOk) WarnCard(
                        "Activa el servicio de accesibilidad \"App Inspector\": detecta la app en primer plano " +
                            "para mostrar la burbuja.",
                        "Abrir ajustes",
                    ) {
                        ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Exportar cada sesión a Documents al cerrarla", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "$EXPORT_PRIVACY Si el Inspector se cierra a la fuerza, se exporta al volver a abrirse.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = exportOnClose, onCheckedChange = { vm.setExportOnClose(it) })
                    }
                    OutlinedTextField(
                        value = query, onValueChange = { query = it }, singleLine = true,
                        label = { Text("Buscar app") }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            val shown = apps
                .filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
                .sortedBy { if (it.pkg in enabled) 0 else 1 }
            items(shown, key = { it.pkg }) { app ->
                AppItem(
                    app = app, enabled = app.pkg in enabled, live = live[app.pkg],
                    sessions = sessions[app.pkg].orEmpty(), storeError = storeErrors[app.pkg],
                    fromStart = fromStart[app.pkg] ?: false,
                    onFromStart = { fromStart[app.pkg] = it },
                    excDeep = app.pkg in excDeep, onExcDeep = { vm.setExcDeep(app.pkg, it) },
                    allowCall = app.pkg in allowCall, onAllowCall = { if (it) allowCallFor = app.pkg else vm.setAllowCall(app.pkg, false) },
                    intervene = app.pkg in interveneOn, onIntervene = { vm.setIntervene(app.pkg, it) },
                    mapping = mappings[app.pkg], onImportMapping = { confirmFor = app.pkg },
                    onToggle = { vm.setEnabled(app.pkg, it) },
                    onLaunch = { vm.launch(app.pkg, fromStart[app.pkg] ?: false) },
                    onReconnect = { vm.reconnect(app.pkg) },
                    onRename = { id, name -> vm.rename(app.pkg, id, name) },
                    onDelete = { id -> vm.delete(app.pkg, id) },
                    onExport = { id -> vm.exportSession(app.pkg, id) },
                    sessionMessage = sessionMessage[app.pkg], busy = sessionBusy[app.pkg], onCancelBusy = { vm.cancelSessionJob(app.pkg) },
                )
            }
        }
    }
}

@Composable
private fun DaemonCard(ok: Boolean?) {
    val (msg, warn) = when (ok) {
        null -> "Comprobando inspectord…" to false
        true -> "inspectord responde (root listo)" to false
        false -> "inspectord no responde. En el PC ejecuta:\ntools\\start-daemon.ps1" to true
    }
    Card(
        colors = if (warn) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        } else {
            CardDefaults.cardColors()
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(msg, Modifier.padding(12.dp)) }
}

@Composable
private fun WarnCard(msg: String, action: String, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(msg, Modifier.weight(1f))
            TextButton(onClick = onClick) { Text(action) }
        }
    }
}

@Composable
private fun AppItem(
    app: AppEntry, enabled: Boolean, live: LiveSession?, sessions: List<SessionInfo>, storeError: String?,
    fromStart: Boolean, onFromStart: (Boolean) -> Unit, excDeep: Boolean, onExcDeep: (Boolean) -> Unit, allowCall: Boolean, onAllowCall: (Boolean) -> Unit, intervene: Boolean, onIntervene: (Boolean) -> Unit, onToggle: (Boolean) -> Unit, onLaunch: () -> Unit, onReconnect: () -> Unit,
    onRename: (Long, String) -> Unit, onDelete: (Long) -> Unit, mapping: MappingState?, onImportMapping: () -> Unit,
    onExport: (Long) -> Unit, sessionMessage: String?, busy: String?, onCancelBusy: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(app.label, style = MaterialTheme.typography.titleMedium)
                    Text(app.pkg, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
                Text(if (enabled) "Habilitada" else "Habilitar", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(8.dp))
                Switch(checked = enabled, onCheckedChange = onToggle)
            }
            if (!enabled) return@Column
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onLaunch, enabled = live?.state != SessionState.STARTING) { Text("Lanzar con inspector") }
                if (live?.state == SessionState.DISCONNECTED) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onReconnect) { Text("Reconectar") }
                }
                Spacer(Modifier.width(8.dp))
                Checkbox(checked = fromStart, onCheckedChange = onFromStart)
                Text("capturar desde el arranque", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = excDeep, onCheckedChange = onExcDeep)
                Text(EXC_DEEP_LABEL, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = allowCall, onCheckedChange = onAllowCall)
                Spacer(Modifier.width(8.dp))
                Text(ALLOW_CALL_LABEL, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = intervene, onCheckedChange = onIntervene, modifier = Modifier.semantics { contentDescription = "Permitir intervenir en ${app.label}" })
                Spacer(Modifier.width(8.dp))
                Text(INTERVENE_LABEL, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            }
            if (intervene) Text(INTERVENE_WARNING, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(mappingLine(mapping), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = onImportMapping,
                    modifier = Modifier.semantics { contentDescription = "Importar el mapping.txt de R8 de ${app.label}" },
                ) { Text("Importar") }
            }
            mapping?.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            liveStatusText(live)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (live?.state == SessionState.FAILED || live?.state == SessionState.DISCONNECTED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
            storeError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            if (sessions.isEmpty()) Text("Sin sesiones guardadas", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(busy ?: sessionMessage ?: "", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                if (busy != null) TextButton(onClick = onCancelBusy) { Text("Cancelar") }
            }
            val liveId = live
                ?.takeIf { it.state == SessionState.STARTING || it.state == SessionState.RECORDING }
                ?.sessionId
            sessions.forEach { s -> SessionItem(s, isLive = s.id == liveId, onRename = onRename, onDelete = onDelete, onExport = onExport, canExport = busy == null) }
        }
    }
}

@Composable
private fun SessionItem(s: SessionInfo, isLive: Boolean, onRename: (Long, String) -> Unit, onDelete: (Long) -> Unit, onExport: (Long) -> Unit, canExport: Boolean) {
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(s.name, style = MaterialTheme.typography.bodyMedium)
            remember(s.nativeLibs) { NativeLibsJson.decode(s.nativeLibs) }.takeIf { it.isNotEmpty() }?.let {
                Text(nativeWarning(it),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Text(
                dateFmt.format(Date(s.startedAt)) + " · versión ${s.versionName} · ${s.eventCount} eventos · " +
                    "${s.dropped} descartes" + (if (s.endedAt == null) " · abierta" else " · cerrada"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        TextButton(onClick = { onExport(s.id) }, enabled = !isLive && canExport) { Text("Exportar") }
        TextButton(onClick = { renaming = true }) { Text("Renombrar") }
        // La sesión que se está grabando no se borra: el grabador fallaría al insertar.
        TextButton(onClick = { deleting = true }, enabled = !isLive) { Text("Borrar") }
    }
    if (renaming) {
        var name by remember { mutableStateOf(s.name) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Renombrar sesión") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    renaming = false
                    if (name.isNotBlank()) onRename(s.id, name.trim())
                }) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancelar") } },
        )
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Borrar sesión") },
            text = { Text("¿Borrar \"${s.name}\" y sus ${s.eventCount} eventos?") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    onDelete(s.id)
                }) { Text("Borrar") }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancelar") } },
        )
    }
}
