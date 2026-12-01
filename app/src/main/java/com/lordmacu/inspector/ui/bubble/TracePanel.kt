package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.ExperimentalFoundationApi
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
import com.lordmacu.inspector.store.EventRow
import com.lordmacu.inspector.store.SessionStore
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

internal class TraceFeed(private val store: SessionStore, private val sessionId: Long) {
    private val mutex = Mutex()
    private var lastSeq = 0L
    val rows = MutableStateFlow<List<EventRow>>(emptyList())
    val defs = MutableStateFlow<Map<Long, AgentMessage.MethodDef>>(emptyMap())
    val threads = MutableStateFlow<Map<Int, String>>(emptyMap())
    val follow = MutableStateFlow(true)

    suspend fun run(latestCount: () -> Long) = withContext(Dispatchers.IO) {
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
            if (first <= 1) return@withLock
            val after = (first - 1 - PAGE).coerceAtLeast(0)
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
        if (page.any { it.message.key !in d }) defs.value = store.methods(sessionId)
        val t = threads.value
        if (page.any { it.message.tid !in t }) threads.value = store.threads(sessionId)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TracePanel(ctrl: BubbleController, pkg: String, live: LiveSession) {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val feed = remember(store, live.sessionId) { TraceFeed(store, live.sessionId) }
    val currentLive by rememberUpdatedState(live)
    LaunchedEffect(feed) { feed.run { currentLive.eventCount } }

    val rows by feed.rows.collectAsState()
    val defs by feed.defs.collectAsState()
    val threads by feed.threads.collectAsState()
    val follow by feed.follow.collectAsState()
    var query by remember { mutableStateOf("") }
    var selected by remember(feed) { mutableStateOf<EventRow?>(null) }
    var detail by remember(feed) { mutableStateOf<EventRow?>(null) }
    val listState = rememberLazyListState()

    val shown = remember(rows, defs, query) {
        val q = query.trim()
        val lines = rows.mapNotNull { r -> TextFormat.line(r.message, defs)?.let { r to it } }
        if (q.isEmpty()) lines else lines.filter { it.second.contains(q, ignoreCase = true) }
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
    LaunchedEffect(feed, follow) {
        if (!follow) snapshotFlow { listState.firstVisibleItemIndex }.filter { it == 0 }.collect { feed.loadOlder() }
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { ctrl.setCapturing(pkg, !live.capturing) }) {
                Box(Modifier.size(10.dp).background(if (live.capturing) Color(0xFFE53935) else Color.Gray, CircleShape))
                Text(if (live.capturing) " Pausar" else " Grabar")
            }
            Spacer(Modifier.width(6.dp))
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("Buscar", fontSize = 12.sp) },
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (!follow) TextButton(onClick = { feed.follow.value = true }) { Text("Seguir") }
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
                        eventDetail(d, defs, threads).forEach {
                            Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)
                        }
                    }
                }
            }
        }
        val sel = selected
        val prefix = sel?.let { defs[it.message.key] }?.let { classPackagePrefix(it.classSig) }
        if (sel != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                if (prefix == null) Text("Método desconocido", fontSize = 12.sp, modifier = Modifier.weight(1f))
                if (prefix != null) {
                    TextButton(onClick = { ctrl.mute(pkg, prefix); selected = null }, modifier = Modifier.weight(1f)) {
                        Text(
                            muteLabel(prefix),
                            fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TextButton(onClick = { selected = null }) { Text("Cancelar") }
            }
        } else {
            Text(
                "${live.eventCount} eventos" + (if (live.hooks > 0) " · ${live.hooks} ganchos" else "") + (if (live.dropped > 0) " · ${live.dropped} descartados" else "") +
                    " · mostrando ${shown.size}" + if (follow) " · siguiendo" else "",
                fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(vertical = 2.dp),
            )
        }
    }
}
