package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.produceState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.ui.NameResolver
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.bubble.intervene.IvDraft
import com.lordmacu.inspector.store.EventRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.TraceQuery
import com.lordmacu.inspector.store.SearchState
import com.lordmacu.inspector.store.TraceSearchRun
import kotlinx.coroutines.ensureActive
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PAGE = 500
private const val MAX_ROWS = 2_000
private const val POLL_MS = 300L
private const val DEFS_RETRY_MS = 5_000L

private val AgentMessage.key: Long get() = when (this) {
    is AgentMessage.Enter -> key
    is AgentMessage.Exit -> key
    else -> 0L
}

private val AgentMessage.tid: Int get() = when (this) {
    is AgentMessage.Enter -> tid
    is AgentMessage.Exit -> tid
    else -> 0
}

/**
 * Prefijo para silenciar la clase del método: su paquete con punto final (`com.a.`); si la clase no tiene
 * paquete (R8 `-repackageclasses`), `a;`, que el agente compara como `La;` y solo coincide con esa clase.
 */
internal fun classPackagePrefix(classSig: String): String {
    val cls = classSig.removePrefix("L").removeSuffix(";").replace('/', '.')
    val dot = cls.lastIndexOf('.')
    return if (dot < 0) "$cls;" else cls.substring(0, dot + 1)
}

/** Texto del botón: "Silenciar com.a" o "Silenciar clase a". */
internal fun muteLabel(prefix: String): String =
    if (prefix.endsWith(";")) "Silenciar clase ${prefix.removeSuffix(";")}" else "Silenciar ${prefix.removeSuffix(".")}"


/**
 * Ventana de eventos paginada desde [SessionStore]: nunca tiene en memoria más de [MAX_ROWS].
 * En modo seguir lee la cola cada [POLL_MS]; si va atrasada más de una página, salta a las últimas [PAGE].
 */
private fun dottedClass(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')

/** Detalle completo de un evento, sin cortar: cabecera, método con firma y cada argumento o el retorno. */
internal fun eventDetail(row: EventRow, defs: Map<Long, AgentMessage.MethodDef>, threads: Map<Int, String>): List<String> {
    val m = row.message
    val def = defs[m.key]
    val method = def?.let { dottedClass(it.classSig) + "." + it.name + it.sig } ?: ("0x" + java.lang.Long.toHexString(m.key))
    val (depth, ts) = when (m) {
        is AgentMessage.Enter -> m.depth to m.ts
        is AgentMessage.Exit -> m.depth to m.ts
        else -> 0 to 0L
    }
    val head = "#${row.seq} · hilo ${threads[m.tid] ?: "?"} (${m.tid}) · profundidad $depth · t=$ts ns"
    fun v(x: WireValue): String = when (x) {
        is WireValue.Boxed -> dottedClass(x.classSig).substringAfterLast('.') + "(" + v(x.value) + ")"
        is WireValue.Obj -> dottedClass(x.classSig) + "@" + Integer.toHexString(x.hash)
        is WireValue.Arr -> dottedClass(x.classSig) + " length=" + x.length + " @" + Integer.toHexString(x.hash)
        is WireValue.Str -> TextFormat.value(x) + if (x.truncated) "  (cortado por el agente)" else ""
        else -> TextFormat.value(x)
    }
    return when (m) {
        is AgentMessage.Enter -> listOf(head, "→ $method") +
            (if (m.args.isEmpty()) listOf("(sin argumentos)") else m.args.mapIndexed { i, a -> "arg$i = ${v(a)}" })
        is AgentMessage.Exit -> listOf(
            head, "← $method",
            when {
                m.threw -> "terminó lanzando una excepción"
                m.value is WireValue.Void -> "retorno: (void)"
                else -> "retorno = ${v(m.value)}"
            },
        )
        else -> listOf(head)
    }
}

/**
 * [seqRange] (tramo de una pantalla): sin "seguir"; solo se pagina dentro del rango, empezando por su cola.
 * Sin rango es la traza completa de siempre.
 */
internal class TraceFeed(private val store: SessionStore, private val sessionId: Long, private val seqRange: LongRange? = null) {
    private val mutex = Mutex()
    private var lastSeq = 0L
    private var defsRow = 0L
    private var lastDefsTry = 0L
    val rows = MutableStateFlow<List<EventRow>>(emptyList())
    val defs = MutableStateFlow<Map<Long, AgentMessage.MethodDef>>(emptyMap())
    val threads = MutableStateFlow<Map<Int, String>>(emptyMap())
    val follow = MutableStateFlow(seqRange == null)

    /** Primera página del rango (sus últimas [PAGE] filas); el resto llega con [loadOlder]. */
    suspend fun loadInitial() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val r = seqRange ?: return@withLock
            if (r.isEmpty()) return@withLock
            val after = maxOf(r.first - 1, r.last - PAGE, 0L)
            val page = runCatching { store.events(sessionId, after, (r.last - after).toInt()) }.getOrNull()
            if (page.isNullOrEmpty()) return@withLock
            refreshNames(page)
            rows.value = page
            lastSeq = page.last().seq
        }
    }

    suspend fun run(latestCount: () -> Long) = withContext(Dispatchers.IO) {
        if (seqRange != null) { loadInitial(); return@withContext }
        while (isActive) {
            if (follow.value) runCatching { pollTail(latestCount()) }
            delay(POLL_MS)
        }
    }

    private suspend fun pollTail(count: Long) = mutex.withLock {
        val tailStart = count - PAGE
        val jump = tailStart > lastSeq
        val page = store.events(sessionId, if (jump) tailStart else lastSeq, PAGE)
        if (page.isEmpty()) return@withLock
        refreshNames(page)
        // Siguiendo, la ventana se queda en las últimas PAGE filas; solo loadOlder la hace crecer.
        rows.value = if (jump) page else (rows.value + page).takeLast(PAGE)
        lastSeq = page.last().seq
    }

    /**
     * Página anterior (al llegar arriba sin seguir); recorta lo más nuevo si pasa de [MAX_ROWS]. Un error de SQLite
     * se ignora (se reintenta al volver arriba): la corrutina de Compose no debe propagarlo y tumbar el proceso.
     */
    suspend fun loadOlder() = withContext(Dispatchers.IO) {
        try {
            loadOlderLocked()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Inspector", "traza: página anterior", e)
        }
    }

    private suspend fun loadOlderLocked() {
        mutex.withLock {
            val first = rows.value.firstOrNull()?.seq ?: return@withLock
            val lower = (seqRange?.first ?: 1L).coerceAtLeast(1L)
            if (first <= lower) return@withLock
            val after = maxOf(first - 1 - PAGE, lower - 1, 0L)
            val page = runCatching { store.events(sessionId, after, (first - 1 - after).toInt()) }.getOrNull()
            if (page.isNullOrEmpty()) return@withLock
            refreshNames(page)
            val merged = (page + rows.value).take(MAX_ROWS)
            rows.value = merged
            lastSeq = merged.last().seq
        }
    }

    /** Recarga métodos/hilos solo cuando aparece una clave o un hilo desconocido. */
    private fun refreshNames(page: List<EventRow>) {
        val d = defs.value
        val now = System.currentTimeMillis()
        // Un METHOD_DEF que nunca llega no debe releer la tabla cada 300 ms: reintento como mucho cada 5 s.
        if (page.any { it.message.key !in d } && now - lastDefsTry >= DEFS_RETRY_MS) {
            lastDefsTry = now
            val merged = HashMap(d)
            while (true) {
                val more = store.methodsSince(sessionId, defsRow, 2000)
                if (more.isEmpty()) break
                more.forEach { (row, m) -> merged[m.key] = m; defsRow = row }
            }
            if (merged.size != d.size) defs.value = merged
        }
        val t = threads.value
        if (page.any { it.message.tid !in t }) threads.value = store.threads(sessionId)
    }
}

/** Filtro de la traza por el tramo de una pantalla: eventos con `seq` en [range]; [label] es su nombre mostrado. */
internal data class TraceFilter(val range: LongRange, val label: String)

/** Definiciones con nombres reales, resueltas solo al consultarlas (una traza no pide más que los métodos que muestra). */
internal fun resolvedDefs(defs: Map<Long, AgentMessage.MethodDef>, names: NameResolver): Map<Long, AgentMessage.MethodDef> {
    if (names === NameResolver.Raw) return defs
    val cache = java.util.concurrent.ConcurrentHashMap<Long, AgentMessage.MethodDef>()  // se usa desde Default y desde main
    return object : AbstractMap<Long, AgentMessage.MethodDef>() {
        // Iterar y consultar dan lo mismo: nombres reales.
        override val entries: Set<Map.Entry<Long, AgentMessage.MethodDef>>
            get() = defs.keys.mapNotNull { k -> get(k)?.let { java.util.AbstractMap.SimpleImmutableEntry(k, it) } }.toSet()
        override fun get(key: Long): AgentMessage.MethodDef? = cache[key] ?: defs[key]?.let { names.def(it).also { r -> cache[key] = r } }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TracePanel(ctrl: BubbleController, pkg: String, live: LiveSession, filter: TraceFilter? = null, onClearFilter: () -> Unit = {}, onFollow: (Follow) -> Unit = {}, onIntervene: ((IvDraft) -> Unit)? = null, onCapture: (com.lordmacu.inspector.capture.CaptureConfig) -> Unit = {}) {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val feed = remember(store, live.sessionId, filter?.range) { TraceFeed(store, live.sessionId, filter?.range) }
    val mapping by produceState<Deobfuscator?>(null, pkg, live.sessionId) { value = withContext(Dispatchers.IO) { ctrl.deobfuscatorFor(pkg, live.sessionId) } }
    var real by remember { mutableStateOf(true) }
    val names = remember(mapping, real) { if (real) NameResolver.of(mapping) else NameResolver.Raw }
    val currentLive by rememberUpdatedState(live)
    LaunchedEffect(feed) { feed.run { currentLive.eventCount } }

    val feedRows by feed.rows.collectAsState()
    val feedDefs by feed.defs.collectAsState()
    val feedThreads by feed.threads.collectAsState()
    val feedFollow by feed.follow.collectAsState()
    // Búsqueda/filtros sobre toda la sesión (no solo la ventana en memoria): sin "seguir", paginada por la consulta.
    var tq by remember { mutableStateOf(TraceQuery()) }
    val searching = !tq.isEmpty
    // Se refrescan al crecer la sesión (hilos y pantallas nuevos), no por página de resultados.
    val allThreads by produceState(emptyMap<Int, String>(), store, live.sessionId, live.eventCount / 500) { value = withContext(Dispatchers.IO) { runCatching { store.threads(live.sessionId) }.getOrDefault(emptyMap()) } }
    val allScreens by produceState(emptyList<com.lordmacu.inspector.screens.ScreenSpan>(), store, live.sessionId, live.eventCount / 500) { value = withContext(Dispatchers.IO) { runCatching { store.screens(live.sessionId) }.getOrDefault(emptyList()) } }
    val effQ = remember(tq, filter?.range) { if (tq.seqRange == null && filter != null) tq.copy(seqRange = filter.range) else tq }
    // Estado por consulta: arranca "ocupado" para no mostrar "Sin resultados" durante la espera de tecleo.
    var ss by remember(effQ, mapping) { mutableStateOf(SearchState()) }
    var busy by remember(effQ, mapping) { mutableStateOf(searching) }
    var paused by remember(effQ, mapping) { mutableStateOf(false) }
    var more by remember(effQ, mapping) { mutableStateOf(0) }  // sube con "Cargar más" / "Continuar"
    LaunchedEffect(effQ, mapping, more, paused) {
        if (!searching || paused) { busy = false; return@LaunchedEffect }
        busy = true
        try {
            if (ss.scannedUpTo == 0L) delay(300)  // espera a que termine de teclear
            val run = withContext(Dispatchers.Default) { TraceSearchRun(store, live.sessionId, effQ, mapping) }
            val before = ss.rows.size
            while (!ss.done && ss.rows.size - before < PAGE) {
                val next = withContext(Dispatchers.IO) { run.step(ss, PAGE - (ss.rows.size - before)) }
                ensureActive()  // un resultado viejo nunca pisa al de la consulta nueva
                ss = next
            }
        } finally { busy = false }
    }
    val rows = if (searching) ss.rows else feedRows
    val defs = if (searching) ss.defs else feedDefs
    val threads = if (searching) ss.threads else feedThreads
    val follow = feedFollow && !searching
    val shownDefs = remember(defs, names) { resolvedDefs(defs, names) }
    var selected by remember(feed) { mutableStateOf<EventRow?>(null) }
    var detail by remember(feed) { mutableStateOf<EventRow?>(null) }
    val listState = rememberLazyListState()

    // Formato (y traducción con el mapping) fuera del hilo principal: con miles de clases y 500+ filas daría tirones.
    val shown by produceState(emptyList<Pair<EventRow, String>>(), rows, defs, names) {  // no shownDefs: su equals resolvería todo en main
        val shownDefs = resolvedDefs(defs, names)
        value = withContext(Dispatchers.Default) {
            rows.mapNotNull { r -> TextFormat.line(r.message, shownDefs)?.let { r to it } }
        }
    }

    // Desplazar hacia arriba con el dedo desactiva "seguir".
    val stopFollow = remember(feed) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) feed.follow.value = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(shown.size, shown.lastOrNull()?.first?.seq, follow) {
        if (follow && shown.isNotEmpty()) listState.scrollToItem(shown.lastIndex)
    }
    // Un tramo de pantalla abre en su cola, como la traza que sigue.
    LaunchedEffect(feed, shown.isNotEmpty()) {
        if (filter != null && shown.isNotEmpty()) listState.scrollToItem(shown.lastIndex)
    }
    LaunchedEffect(feed, follow, searching) {
        if (!follow && !searching) snapshotFlow { listState.firstVisibleItemIndex }.filter { it == 0 }.collect { feed.loadOlder() }
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { ctrl.setCapturing(pkg, !live.capturing) }) {
                Box(Modifier.size(10.dp).background(if (live.capturing) Color(0xFFE53935) else Color.Gray, CircleShape))
                Text(if (live.capturing) " Pausar" else " Grabar")
            }
            Spacer(Modifier.width(6.dp))
            Spacer(Modifier.weight(1f))
            if (!follow && filter == null && !searching) TextButton(onClick = { feed.follow.value = true }) { Text("Seguir") }
        }
        TraceFilterBar(tq, { tq = it }, allThreads, allScreens, busy, if (searching) searchStatus(ss, busy, paused, live.eventCount) else null, onCancel = { paused = true })
        if (filter != null || mapping != null) {
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (filter != null) {
                    FilterChip(
                        selected = true, onClick = onClearFilter,
                        label = { Text("Pantalla: ${filter.label} ✕", fontSize = 11.sp) },
                        modifier = Modifier.semantics { contentDescription = "Filtro por pantalla ${filter.label}. Tocar para quitarlo" },
                    )
                }
                if (mapping != null) {
                    FilterChip(
                        selected = real, onClick = { real = !real },
                        label = { Text(if (real) "R8 · nombres reales" else "R8 · ofuscados", fontSize = 11.sp) },
                        modifier = Modifier.padding(start = 4.dp).semantics {
                            contentDescription = if (real) "Mostrando nombres reales con el mapping de R8. Tocar para ver los ofuscados"
                            else "Mostrando nombres ofuscados. Tocar para ver los reales"
                        },
                    )
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().nestedScroll(stopFollow),
        ) {
            items(shown, key = { it.first.seq }) { (row, text) ->
                val tid = row.message.tid
                Text(
                    "[" + (threads[tid] ?: "$tid") + "] " + text,
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (row.message is AgentMessage.Exit && (row.message as AgentMessage.Exit).threw) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (selected?.seq == row.seq) Color(0x33FFFFFF) else Color.Transparent)
                        // Tocar: detalle completo; mantener: silenciar.
                        .combinedClickable(onClick = { selected = null; detail = row }, onLongClick = { detail = null; selected = row })
                        .padding(vertical = 1.dp),
                )
            }
        }
        if (searching && !busy && !ss.done) TextButton(onClick = { paused = false; more++ }) { Text(if (paused) "Continuar la búsqueda" else "Cargar más resultados") }
        detail?.let { d ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .background(Color(0x22FFFFFF))
                    .padding(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Detalle", fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { detail = null }) { Text("Cerrar") }
                }
                SelectionContainer {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        eventDetail(d, shownDefs, threads).forEach {
                            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)
                        }
                        FollowButtons(followTargets(d.message), names, onFollow)
                        defs[d.message.key]?.let { def ->
                            if (onIntervene != null) Row(Modifier.horizontalScroll(rememberScrollState())) {
                                TextButton(onClick = { onIntervene(IvDraft.Bp(def.classSig, def.name, def.sig)) }) { Text("Parar aquí", fontSize = 12.sp) }
                                TextButton(onClick = { onIntervene(IvDraft.Rule(def.classSig, def.name, def.sig, 0)) }) { Text("Hacer que devuelva…", fontSize = 12.sp) }
                                TextButton(onClick = { onIntervene(IvDraft.Rule(def.classSig, def.name, def.sig, 1)) }) { Text("Cambiar argumento…", fontSize = 12.sp) }
                            }
                            TextButton(onClick = { onCapture(captureDraft(def, NameResolver.of(mapping))) }) {
                                Text("Capturar objetos de este método", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        val sel = selected
        val prefix = sel?.let { defs[it.message.key] }?.let { classPackagePrefix(it.classSig) }  // el filtro del agente usa nombres ofuscados
        if (sel != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                if (prefix == null) Text("Método desconocido", fontSize = 12.sp, modifier = Modifier.weight(1f))
                else if (names !== NameResolver.Raw) Text("El prefijo ofuscado puede cubrir varios paquetes reales", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.weight(0.6f))
                if (prefix != null) {
                    TextButton(onClick = { ctrl.mute(pkg, prefix); selected = null }, modifier = Modifier.weight(1f)) {
                        Text(
                            // Se muestra el nombre real (el de la lista) pero se silencia el prefijo ofuscado, que es el que compara el agente.
                            muteLabel(sel?.let { defs[it.message.key] }?.let { classPackagePrefix(names.def(it).classSig) } ?: prefix),
                            fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TextButton(onClick = { selected = null }) { Text("Cancelar") }
            }
        } else {
            Text(
                "${live.eventCount} eventos" + (if (live.hooks > 0) " · ${live.hooks} ganchos" else "") + (if (live.dropped > 0) " · ${live.dropped} descartados" else "") +
                     (filter?.let { " · tramo #${it.range.first}–#${it.range.last}" } ?: "") + " · mostrando ${shown.size}" + if (follow) " · siguiendo" else "",
                fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 2.dp),
            )
        }
    }
}
