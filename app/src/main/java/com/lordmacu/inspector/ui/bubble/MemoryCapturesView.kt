package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.capture.Capture
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CaptureConfigStore
import com.lordmacu.inspector.capture.CapturePlanner
import com.lordmacu.inspector.capture.CaptureRepo
import com.lordmacu.inspector.capture.CaptureRow
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.TextFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Capturas: métodos configurados (con omitidas/recortadas en vivo), capturas guardadas de la sesión (más nuevas arriba,
 * filtro por método y búsqueda por texto) y el detalle de una captura. [env] puede faltar (sin conexión): solo se pierde "Ver estado actual".
 * Todo el estado vive en [CapturesState] (cambiar de subvista no lo pierde).
 */
@Composable
internal fun MemoryCapturesView(
    ctrl: BubbleController, pkg: String, live: LiveSession, env: MemEnv?, draft: CaptureConfig?, onDraftUsed: () -> Unit, st: MemoryUiState,
) {
    val cs = st.cap
    val scope = rememberCoroutineScope()
    val repo by produceState<CaptureRepo?>(null, pkg, live.sessionId, env) {
        value = withContext(Dispatchers.IO) { runCatching { ctrl.captureRepo(pkg, live.sessionId) }.getOrNull() }
    }
    // Ancla de la hora: el `ts` del agente es CLOCK_MONOTONIC (el mismo reloj que System.nanoTime de este proceso en el mismo dispositivo).
    val startedAt by produceState(0L, pkg, live.sessionId) {
        value = withContext(Dispatchers.IO) { runCatching { ctrl.storeFor(pkg).sessions().firstOrNull { it.id == live.sessionId }?.startedAt }.getOrNull() ?: 0L }
    }
    // Ancla nueva en cada conversión: una captura posterior a abrir la vista no debe salir "del futuro".
    fun wall(ts: Long): Long? = if (startedAt == 0L) null else wallClockOf(ts, System.currentTimeMillis(), System.nanoTime(), startedAt)

    LaunchedEffect(pkg) {
        if (cs.configs == null) cs.configs = withContext(Dispatchers.IO) { runCatching { ctrl.captureConfigs(pkg) }.getOrDefault(emptyList()) }
    }
    LaunchedEffect(draft) {
        if (draft != null) {
            // Si ya existe esa captura se edita la existente.
            val cur = cs.configs ?: withContext(Dispatchers.IO) { runCatching { ctrl.captureConfigs(pkg) }.getOrDefault(emptyList()) }
            cs.editing = cur.firstOrNull { it.key == draft.key }?.let { CaptureEditTarget(it, it) } ?: CaptureEditTarget(null, draft)
            onDraftUsed()
        }
    }
    // Capturas recientes: se refrescan mientras la vista está abierta (la lectura va en IO).
    var recent by remember(pkg, live.sessionId) { mutableStateOf<List<CaptureRow>>(emptyList()) }
    val browsing = cs.searchRows == null && cs.detail == null && cs.editing == null
    LaunchedEffect(repo, cs.filter, browsing) {
        val r = repo ?: return@LaunchedEffect
        if (!browsing) return@LaunchedEffect
        while (true) {
            recent = withContext(Dispatchers.IO) { runCatching { r.latest(cs.filter, 200) }.getOrDefault(recent) }
            delay(1500)
        }
    }
    val ready = cs.configs != null
    val cfgs = cs.configs ?: emptyList()
    val hookNames = remember(cfgs) { CapturePlanner.hookNames(cfgs) }

    /** Aplica [f] sobre lo último guardado (leído en IO) y guarda; los guardados van de uno en uno. */
    fun update(f: (List<CaptureConfig>) -> List<CaptureConfig>) {
        scope.launch {
            cs.saveLock.withLock {
                val (next, dropped) = withContext(NonCancellable + Dispatchers.IO) {
                    val next = f(ctrl.captureConfigs(pkg))
                    next to ctrl.saveCaptureConfigs(pkg, next)
                }
                cs.configs = next.associateBy { it.key }.values.take(CaptureConfigStore.MAX)
                cs.msg = when {
                    dropped == null -> "No se pudo guardar: el servicio del Inspector no responde"
                    dropped > 0 -> "Se guardó, pero $dropped quedaron fuera por el tope de ${CaptureConfigStore.MAX}"
                    else -> "Guardado. Se aplica al relanzar o reconectar la app."
                }
            }
        }
    }

    cs.editing?.let { e ->
        val known = st.histoItems
        CaptureEditor(
            e.cfg, { q -> env?.suggestClasses(q, known.map { it.name }) ?: emptyList() },
            onSave = { c -> update { cur -> upsertConfig(cur, e.old, c) }; cs.editing = null }, onCancel = { cs.editing = null },
        )
        return
    }
    cs.detail?.let { c ->
        CaptureDetail(c, env, st, ::wall) { cs.detail = null }
        return
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            item {
                Text("Capturas configuradas: ${cfgs.size} de ${CaptureConfigStore.MAX}", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = ready && cfgs.size < CaptureConfigStore.MAX, onClick = { cs.editing = CaptureEditTarget(null, CaptureConfig("", "")) }) { Text("Nueva") }
                    TextButton(enabled = repo != null && !cs.reindexing, onClick = {
                        val r = repo ?: return@TextButton
                        cs.reindexing = true; cs.reindexCancel = false
                        scope.launch {
                            val n = try {
                                withContext(Dispatchers.IO) { r.reindex { !cs.reindexCancel } }
                            } catch (e: CancellationException) { throw e } catch (e: Exception) { -1 }
                            cs.msg = if (n < 0) "No se pudo reindexar" else reindexMessage(n)
                            cs.reindexing = false
                        }
                    }) { Text(if (cs.reindexing) "Reindexando…" else "Reindexar") }
                    if (cs.reindexing) TextButton(onClick = { cs.reindexCancel = true }) { Text("Cancelar") }
                }
                Notice("El texto de cada captura usa el mapping que había al grabarla. Si el mapping llegó después, toca Reindexar para buscar con los nombres reales.")
                cs.msg?.let { Text(it, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) }
            }
            if (ready && cfgs.isEmpty()) item {
                Text("Aún no hay métodos configurados. Toca Nueva, o abre un evento de la Traza y elige \"Capturar objetos de este método\".", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
            items(cfgs) { c ->
                val lv = live.captures[hookNames[c.key]]
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
                    val title = c.realClass.substringAfterLast('.') + "." + c.realMethod
                    // Toda la fila conmuta y TalkBack lee el método junto al estado.
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = c.on, enabled = ready, role = Role.Switch, onValueChange = { on -> update { cur -> cur.map { if (it.key == c.key) it.copy(on = on) else it } } }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(title + (c.realSig?.let { " $it" } ?: ""), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Text(
                                "profundidad ${c.depth} · hasta ${c.perSec}/s · " + listOfNotNull("this".takeIf { c.copyThis }, "args".takeIf { c.copyArgs }, "retorno".takeIf { c.copyRet }).joinToString("+"),
                                fontSize = 11.sp, color = Color.Gray,
                            )
                            Text(captureLiveText(lv), fontSize = 11.sp, color = Color.Gray)
                        }
                        Switch(checked = c.on, onCheckedChange = null)
                    }
                    Row {
                        TextButton(enabled = ready, onClick = { cs.editing = CaptureEditTarget(c, c) }) { Text("Editar") }
                        TextButton(enabled = ready, onClick = { update { cur -> cur.filter { it.key != c.key } } }) { Text("Quitar") }
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = cs.query, onValueChange = { cs.query = it; if (it.isBlank()) cs.searchRows = null }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp), textStyle = TextStyle(fontSize = 12.sp),
                    placeholder = { Text("Buscar texto en las capturas (máx. 200 resultados)", fontSize = 12.sp) },
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = cs.query.isNotBlank() && repo != null && !cs.searching, onClick = {
                        val r = repo ?: return@Button
                        cs.searching = true
                        scope.launch {
                            try { cs.searchRows = withContext(Dispatchers.IO) { runCatching { r.search(cs.query) }.getOrDefault(emptyList()) } } finally { cs.searching = false }
                        }
                    }) { Text(if (cs.searching) "Buscando…" else "Buscar") }
                    if (cs.searchRows != null) TextButton(onClick = { cs.searchRows = null; cs.query = "" }) { Text("Quitar búsqueda") }
                }
                if (cs.searchRows == null) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    FilterChip(cs.filter == null, { cs.filter = null }, { Text("Todos", fontSize = 11.sp) }, Modifier.padding(end = 4.dp))
                    cfgs.forEach { c ->
                        val n = hookNames[c.key]
                        FilterChip(cs.filter == n, { cs.filter = n }, { Text(c.realClass.substringAfterLast('.') + "." + c.realMethod, fontSize = 11.sp) }, Modifier.padding(end = 4.dp))
                    }
                }
                if (cs.detailBusy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(8.dp))
            }
            val shown = cs.searchRows ?: recent
            if (shown.isEmpty()) item {
                Text(if (cs.searchRows != null) "Sin capturas con ese texto" else "Todavía no hay capturas en esta sesión.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
            items(shown, key = { it.id }) { r ->
                ClickRow(captureRowLine(r, wall(r.ts)), {
                    val rp = repo ?: return@ClickRow
                    if (cs.detailBusy) return@ClickRow
                    cs.detailBusy = true
                    scope.launch {
                        try {
                            val c = withContext(Dispatchers.IO) { runCatching { rp.get(r.id) }.getOrNull() }
                            if (c == null) cs.msg = "No se pudo abrir la captura #${r.id}" else cs.detail = c
                        } finally { cs.detailBusy = false }
                    }
                })
            }
        }
    }
}

/** Una captura: sus copias (this / arg0 / ret…), navegables campo a campo con los hijos no copiados marcados. */
@Composable
private fun CaptureDetail(c: Capture, env: MemEnv?, st: MemoryUiState, wall: (Long) -> Long?, onBack: () -> Unit) {
    var which by remember(c) { mutableStateOf(0) }
    val copy = c.copies.getOrNull(which)
    val scope = rememberCoroutineScope()
    var msg by remember(c) { mutableStateOf<String?>(null) }
    var busy by remember(c) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Volver") }
            Text("#${c.row.id} · " + if (c.row.phase == 1) "retorno" else "entrada", fontSize = 12.sp)
        }
        Notice(wall(c.row.ts)?.let { copyNotice(it) } ?: "Copia tomada en el momento de la llamada; puede no ser atómica si otro hilo la cambiaba.")
        if (c.row.omitted > 0 || c.row.truncated > 0) Notice("omitidas ${c.row.omitted} · recortadas ${c.row.truncated}")
        if (c.copies.isEmpty()) Text("La copia no se pudo leer.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            c.copies.forEachIndexed { i, k -> FilterChip(which == i, { which = i }, { Text(k.step.ifEmpty { "copia ${i + 1}" }, fontSize = 11.sp) }, Modifier.padding(end = 4.dp)) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(8.dp))
        msg?.let { Text(it, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        if (copy != null) CopyView(copy, canCurrent = env != null && !busy) { cls, hash ->
            val e = env ?: return@CopyView
            busy = true; msg = null
            scope.launch {
                try {
                    val r = e.source.byHash(cls, hash)
                    val o = r.value
                    if (o == null) msg = "Ese objeto ya no existe en la app" else st.openObject(ObjReq.Obj(o, r.pauseNs))
                } catch (x: CancellationException) { throw x }
                catch (x: MemorySourceException) { msg = if ((x.status == 5 || x.status == 6) && !x.message.isNullOrBlank()) x.message else statusMessage(x.status) }
                catch (x: Exception) { msg = GENERIC_ERROR }
                finally { busy = false }
            }
        }
    }
}

@Composable
private fun CopyView(copy: ObjCopy, canCurrent: Boolean, onCurrent: (cls: String, hash: Int) -> Unit) {
    // Los nombres de la copia ya vienen reales (CaptureRepo): Raw solo da formato.
    val names = NameResolver.Raw
    val nav = remember(copy) { CopyNav(copy, names) }
    var tick by remember(copy) { mutableStateOf(0) }
    tick.let { }
    val node = nav.node
    if (copy.truncated) Notice("La copia llegó incompleta: faltan nodos")
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = nav.path.size > 1, onClick = { if (nav.back()) tick++ }) { Text("‹ Atrás") }
        Text(copy.step + (nav.path.takeIf { it.isNotEmpty() }?.let { " › " + it.joinToString(" › ") } ?: ""), fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 2)
    }
    if (node == null) {
        Text(TextFormat.value(copy.root) { names.cls(it) }, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
        return
    }
    TextButton(enabled = canCurrent, onClick = { onCurrent(node.classSig, node.hash) }) { Text("Ver estado actual") }
    LazyColumn(Modifier.fillMaxWidth()) {
        itemsIndexed(node.fields) { i, f ->
            val txt = copyFieldLine(f, names)
            if (f.child != null) ClickRow(txt, { if (nav.open(i)) tick++ })
            else Text(txt, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 15.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp))
        }
    }
}
