package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class EditTarget(val old: CaptureConfig?, val cfg: CaptureConfig)

/**
 * Capturas: métodos configurados (con omitidas/recortadas en vivo), capturas guardadas de la sesión (más nuevas arriba,
 * filtro por método y búsqueda por texto) y el detalle de una captura. [env] puede faltar (sin conexión): solo se pierde "Ver estado actual".
 */
@Composable
internal fun MemoryCapturesView(
    ctrl: BubbleController, pkg: String, live: LiveSession, env: MemEnv?, draft: CaptureConfig?, onDraftUsed: () -> Unit, st: MemoryUiState? = null,
) {
    val scope = rememberCoroutineScope()
    var configs by remember(pkg) { mutableStateOf<List<CaptureConfig>?>(null) }
    var editing by remember(pkg) { mutableStateOf<EditTarget?>(null) }
    var msg by remember(pkg) { mutableStateOf<String?>(null) }
    var filter by remember(pkg) { mutableStateOf<String?>(null) }
    var query by remember(pkg) { mutableStateOf("") }
    var searchRows by remember(pkg) { mutableStateOf<List<CaptureRow>?>(null) }
    var detail by remember(pkg) { mutableStateOf<Capture?>(null) }
    var detailError by remember(pkg) { mutableStateOf<String?>(null) }
    var reindexing by remember(pkg) { mutableStateOf<Boolean?>(null) }  // null = no; true = en curso
    val repo by produceState<CaptureRepo?>(null, pkg, live.sessionId, env) {
        value = withContext(Dispatchers.IO) { runCatching { ctrl.captureRepo(pkg, live.sessionId) }.getOrNull() }
    }
    LaunchedEffect(pkg) { configs = withContext(Dispatchers.IO) { runCatching { ctrl.captureConfigs(pkg) }.getOrDefault(emptyList()) } }
    LaunchedEffect(draft) {
        if (draft != null) {
            // Si ya existe esa captura se edita la existente.
            val cur = withContext(Dispatchers.IO) { runCatching { ctrl.captureConfigs(pkg) }.getOrDefault(emptyList()) }
            editing = cur.firstOrNull { it.key == draft.key }?.let { EditTarget(it, it) } ?: EditTarget(null, draft)
            onDraftUsed()
        }
    }
    // Capturas recientes: se refrescan mientras la vista está abierta (la lectura va en IO).
    var recent by remember(pkg, live.sessionId) { mutableStateOf<List<CaptureRow>>(emptyList()) }
    LaunchedEffect(repo, filter, searchRows == null, detail == null && editing == null) {
        val r = repo ?: return@LaunchedEffect
        if (searchRows != null || detail != null || editing != null) return@LaunchedEffect
        while (true) {
            recent = withContext(Dispatchers.IO) { runCatching { r.latest(filter, 200) }.getOrDefault(recent) }
            delay(1500)
        }
    }
    val cfgs = configs ?: emptyList()
    val hookNames = remember(cfgs) { CapturePlanner.hookNames(cfgs) }

    fun save(list: List<CaptureConfig>) {
        scope.launch {
            val dropped = withContext(Dispatchers.IO) { ctrl.saveCaptureConfigs(pkg, list) }
            configs = list.associateBy { it.key }.values.take(CaptureConfigStore.MAX)
            msg = when {
                dropped == null -> "No se pudo guardar: el servicio del Inspector no responde"
                dropped > 0 -> "Se guardó, pero $dropped quedaron fuera por el tope de ${CaptureConfigStore.MAX}"
                else -> "Guardado. Se aplica al relanzar o reconectar la app."
            }
        }
    }

    editing?.let { e ->
        CaptureEditor(
            e.cfg, st?.rows?.map { it.classSig } ?: emptyList(),
            onSave = { c -> save(upsertConfig(cfgs, e.old, c)); editing = null }, onCancel = { editing = null },
        )
        return
    }
    detail?.let { c ->
        CaptureDetail(c, env, st) { detail = null }
        return
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            item {
                Text("Capturas configuradas: ${cfgs.size} de ${CaptureConfigStore.MAX}", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = cfgs.size < CaptureConfigStore.MAX, onClick = { editing = EditTarget(null, CaptureConfig("", "")) }) { Text("Nueva") }
                    TextButton(enabled = repo != null && reindexing == null, onClick = {
                        val r = repo ?: return@TextButton
                        reindexing = true
                        scope.launch {
                            val n = try {
                                withContext(Dispatchers.IO) { r.reindex { reindexing == true } }
                            } catch (e: CancellationException) { throw e } catch (e: Exception) { -1 }
                            msg = if (n < 0) "No se pudo reindexar" else "Reindexadas $n capturas con los nombres de ahora"
                            reindexing = null
                        }
                    }) { Text(if (reindexing == true) "Reindexando…" else "Reindexar") }
                    if (reindexing == true) TextButton(onClick = { reindexing = false }) { Text("Cancelar") }
                }
                Notice("El texto de cada captura usa el mapping que había al grabarla. Si el mapping llegó después, toca Reindexar para buscar con los nombres reales.")
                msg?.let { Text(it, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) }
            }
            if (configs != null && cfgs.isEmpty()) item {
                Text("Aún no hay métodos configurados. Toca Nueva, o abre un evento de la Traza y elige \"Capturar objetos de este método\".", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
            items(cfgs) { c ->
                val lv = live.captures[hookNames[c.key]]
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                c.realClass.substringAfterLast('.') + "." + c.realMethod + (c.realSig?.let { " $it" } ?: ""),
                                fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            )
                            Text(
                                "profundidad ${c.depth} · hasta ${c.perSec}/s · " + listOfNotNull("this".takeIf { c.copyThis }, "args".takeIf { c.copyArgs }, "retorno".takeIf { c.copyRet }).joinToString("+"),
                                fontSize = 11.sp, color = Color.Gray,
                            )
                            Text(captureLiveText(lv), fontSize = 11.sp, color = Color.Gray)
                        }
                        Switch(checked = c.on, onCheckedChange = { on -> save(cfgs.map { if (it.key == c.key) it.copy(on = on) else it }) })
                    }
                    Row {
                        TextButton(onClick = { editing = EditTarget(c, c) }) { Text("Editar") }
                        TextButton(onClick = { save(cfgs.filter { it.key != c.key }) }) { Text("Quitar") }
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = query, onValueChange = { query = it; if (it.isBlank()) searchRows = null }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp), textStyle = TextStyle(fontSize = 12.sp),
                    placeholder = { Text("Buscar texto en las capturas", fontSize = 12.sp) },
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = query.isNotBlank() && repo != null, onClick = {
                        val r = repo ?: return@Button
                        scope.launch { searchRows = withContext(Dispatchers.IO) { runCatching { r.search(query) }.getOrDefault(emptyList()) } }
                    }) { Text("Buscar") }
                    if (searchRows != null) TextButton(onClick = { searchRows = null; query = "" }) { Text("Quitar búsqueda") }
                }
                if (searchRows == null) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    FilterChip(filter == null, { filter = null }, { Text("Todos", fontSize = 11.sp) }, Modifier.padding(end = 4.dp))
                    cfgs.forEach { c ->
                        val n = hookNames[c.key]
                        FilterChip(filter == n, { filter = n }, { Text(c.realClass.substringAfterLast('.') + "." + c.realMethod, fontSize = 11.sp) }, Modifier.padding(end = 4.dp))
                    }
                }
            }
            val shown = searchRows ?: recent
            if (shown.isEmpty()) item {
                Text(if (searchRows != null) "Sin capturas con ese texto" else "Todavía no hay capturas en esta sesión.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
            items(shown, key = { it.id }) { r ->
                ClickRow(rowLine(r), {
                    val rp = repo ?: return@ClickRow
                    scope.launch {
                        detailError = null
                        val c = withContext(Dispatchers.IO) { runCatching { rp.get(r.id) }.getOrNull() }
                        if (c == null) msg = "No se pudo abrir la captura #${r.id}" else detail = c
                    }
                })
            }
        }
    }
}

/** "#12 · retorno · Token{…} · 3 omitidas" (la hora del agente es monotónica, no de pared: se muestra el número de captura). */
private fun rowLine(r: CaptureRow) =
    "#${r.id} · " + r.summary.let { s ->
        // El resumen guardado ya trae tipo, cuerpo y omitidas; si el agente anotó omitidas aparte y no están, se agregan.
        if (r.omitted > 0 && !s.contains("omitida")) "$s · ${r.omitted} " + if (r.omitted == 1) "omitida" else "omitidas" else s
    }

/** Una captura: sus copias (this / arg0 / ret…), navegables campo a campo con los hijos no copiados marcados. */
@Composable
private fun CaptureDetail(c: Capture, env: MemEnv?, st: MemoryUiState?, onBack: () -> Unit) {
    var which by remember(c) { mutableStateOf(0) }
    val copy = c.copies.getOrNull(which)
    val scope = rememberCoroutineScope()
    var msg by remember(c) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Volver") }
            Text("#${c.row.id} · " + if (c.row.phase == 1) "retorno" else "entrada", fontSize = 12.sp)
        }
        Notice("Copia tomada en el momento de la llamada; puede no ser atómica si otro hilo la cambiaba.")
        if (c.row.omitted > 0 || c.row.truncated > 0) Notice("omitidas ${c.row.omitted} · recortadas ${c.row.truncated}")
        if (c.copies.isEmpty()) Text("La copia no se pudo leer.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            c.copies.forEachIndexed { i, k -> FilterChip(which == i, { which = i }, { Text(k.step.ifEmpty { "copia ${i + 1}" }, fontSize = 11.sp) }, Modifier.padding(end = 4.dp)) }
        }
        msg?.let { Text(it, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        if (copy != null) CopyView(copy, env, live = st != null && env != null) { cls, hash ->
            val e = env ?: return@CopyView
            scope.launch {
                try {
                    val r = e.source.byHash(cls, hash)
                    val o = r.value
                    if (o == null) msg = "Ese objeto ya no existe en la app" else st?.openObject(ObjReq.Obj(o))
                } catch (x: CancellationException) { throw x }
                catch (x: MemorySourceException) { msg = if (x.status == 6 && x.message != null) x.message else statusMessage(x.status) }
                catch (x: Exception) { msg = GENERIC_ERROR }
            }
        }
    }
}

@Composable
private fun CopyView(copy: ObjCopy, env: MemEnv?, live: Boolean, onCurrent: (cls: String, hash: Int) -> Unit) {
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
    if (live && env != null) TextButton(onClick = { onCurrent(node.classSig, node.hash) }) { Text("Ver estado actual") }
    LazyColumn(Modifier.fillMaxWidth()) {
        itemsIndexed(node.fields) { i, f ->
            val txt = copyFieldLine(f, names)
            if (f.child != null) ClickRow(txt, { if (nav.open(i)) tick++ })
            else Text(txt, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 15.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp))
        }
    }
}
