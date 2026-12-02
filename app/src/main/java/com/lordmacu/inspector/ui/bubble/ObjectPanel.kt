package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.store.ObjectQueries
import com.lordmacu.inspector.store.ObjectSummary
import com.lordmacu.inspector.store.Occurrence
import com.lordmacu.inspector.store.SessionDeletedException
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Objeto a seguir: [hash] de 32 bits y, si se conoce, su clase (el hash puede repetirse entre clases). */
internal data class Follow(val hash: Int, val classSig: String?)

/** Objetos (Obj/Arr y, en ganchos, el `this`) que aparecen en un evento: los que se pueden seguir desde su detalle. */
internal fun followTargets(m: AgentMessage): List<Follow> = buildList {
    fun add(v: WireValue) {
        when (v) {
            is WireValue.Obj -> add(Follow(v.hash, v.classSig))
            is WireValue.Arr -> add(Follow(v.hash, v.classSig))
            else -> {}
        }
    }
    when (m) {
        is AgentMessage.Enter -> m.args.forEach { add(it) }
        is AgentMessage.Exit -> add(m.value)
        is AgentMessage.Hook -> { m.values.forEach { add(it) }; if (m.objId.toInt() != 0) add(Follow(m.objId.toInt(), null)) }
        else -> {}
    }
}.distinct()

/** Botones "Seguir Clase@hash" de un detalle de evento. */
@Composable
internal fun FollowButtons(targets: List<Follow>, names: com.lordmacu.inspector.ui.NameResolver, onFollow: (Follow) -> Unit) {
    targets.take(8).forEach { t ->
        TextButton(onClick = { onFollow(t) }) {
            Text("Seguir ${t.classSig?.let { names.cls(it).substringAfterLast('.') } ?: "objeto"}@${Integer.toHexString(t.hash)}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

private const val PAGE = 200
private const val MAX_SHOWN = 2_000

/** Panel "Seguir objeto": resumen y todas las apariciones del objeto en la sesión (indexa a pedido; cancelar = Volver). */
@Composable
internal fun ObjectPanel(ctrl: BubbleController, pkg: String, sessionId: Long, target: Follow, onOpenTrace: (TraceFilter) -> Unit = {}, onBack: () -> Unit) {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val names = rememberNames(ctrl, pkg, sessionId)
    var progress by remember(target, sessionId) { mutableStateOf<Float?>(0f) }  // null = indexado
    var error by remember(target, sessionId) { mutableStateOf<String?>(null) }
    var summary by remember(target, sessionId) { mutableStateOf<ObjectSummary?>(null) }
    var rows by remember(target, sessionId) { mutableStateOf(emptyList<Occurrence>()) }
    var exhausted by remember(target, sessionId) { mutableStateOf(false) }
    var more by remember(target, sessionId) { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    var current by remember(target, sessionId) { mutableStateOf<Pair<MemEnv, ObjectSession>?>(null) }  // "Ver estado actual"
    var currentMsg by remember(target, sessionId) { mutableStateOf<String?>(null) }
    var currentBusy by remember(target, sessionId) { mutableStateOf(false) }

    LaunchedEffect(target, sessionId, names) {
        try {
            store.ensureIndexed(sessionId, withContext(Dispatchers.IO) { store.maxSeq(sessionId, "events") }, progress = { progress = it })
            progress = null
            withContext(Dispatchers.IO) { ObjectQueries.summary(store, sessionId, target.hash, target.classSig, names) }.let { summary = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionDeletedException) {
            error = "La sesión ya no existe."
        } catch (e: Exception) {
            error = "No se pudo consultar el objeto (${e.javaClass.simpleName})."
        }
    }
    LaunchedEffect(target, sessionId, names, more, summary != null) {
        if (summary == null || exhausted) return@LaunchedEffect
        try {
            val page = withContext(Dispatchers.IO) {
                ObjectQueries.occurrences(store, sessionId, target.hash, target.classSig, rows.lastOrNull()?.ts ?: Long.MIN_VALUE, PAGE, names)
            }
            rows = rows + page
            exhausted = page.size < PAGE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "No se pudo consultar el objeto (${e.javaClass.simpleName})."
        }
    }

    current?.let { (env, os) -> HeapObjectScreen(env, os) { current = null }; return }
    val liveClass = target.classSig ?: summary?.classSig?.takeIf { it.isNotEmpty() }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(if (progress != null && error == null) "Cancelar" else "← Volver") }
            Text(
                "Seguir " + (target.classSig?.let { names.cls(it).substringAfterLast('.') } ?: summary?.classSig?.takeIf { it.isNotEmpty() }?.let { names.cls(it).substringAfterLast('.') } ?: "objeto") +
                    "@" + Integer.toHexString(target.hash),
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1,
            )
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
        if (liveClass != null && error == null) {
            TextButton(enabled = !currentBusy, onClick = {
                currentBusy = true; currentMsg = null
                scope.launch {
                    try {
                        val env = withContext(Dispatchers.IO) { ctrl.memoryEnv(pkg, sessionId) }
                        if (env == null) { currentMsg = "Sin conexión con la app: el objeto solo se puede ver con la sesión viva"; return@launch }
                        val r = env.source.byHash(env.names.cls(liveClass), target.hash)
                        val o = r.value
                        if (o == null) currentMsg = "Ese objeto ya no existe en la app (o la clase no coincide)"
                        else ObjectSession(scope).also { it.pauseNs = r.pauseNs; it.browser.push(o, null) }.let { current = env to it }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: MemorySourceException) {
                        currentMsg = if ((e.status == 5 || e.status == 6) && !e.message.isNullOrBlank()) e.message else statusMessage(e.status)
                    } catch (e: Exception) {
                        currentMsg = GENERIC_ERROR
                    } finally { currentBusy = false }
                }
            }) { Text(if (currentBusy) "Consultando la app…" else "Ver estado actual") }
            if (currentBusy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 8.dp))
            currentMsg?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 8.dp)) }
        }
        progress?.takeIf { error == null }?.let {
            Text("Indexando… ${(it * 100).toInt()}%", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
            LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().padding(8.dp))
        }
        summary?.let { s ->
            val base = s.firstTs
            Text(
                "${s.count}${if (s.count >= ObjectQueries.SUMMARY_CAP) "+" else ""} apariciones" +
                    (if (s.classSig.isNotEmpty()) " · " + names.cls(s.classSig) else "") +
                    " · duración ${(s.lastTs - s.firstTs) / 1_000_000} ms" +
                    (if (s.screens.isNotEmpty()) " · pantallas: " + s.screens.joinToString(", ") { it.substringAfterLast('.') } else ""),
                fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
            if (rows.isEmpty() && exhausted) Text("Este objeto no aparece en la sesión.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                itemsIndexed(rows) { _, o ->
                    Text(
                        "+${(o.ts - base) / 1_000_000} ms  ${o.label}  #${if (o.src == 0) "t" else "g"}${o.seq}",
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp,
                        modifier = Modifier.fillMaxWidth().let {
                            // Las filas de la traza (src 0) saltan a ese punto; las de ganchos no están en la traza.
                            if (o.src == 0) it.clickable(onClickLabel = "Ver en la traza") { onOpenTrace(TraceFilter(o.seq..o.seq, "#${o.seq}")) } else it
                        }.padding(vertical = 2.dp),
                    )
                }
                if (!exhausted) item {
                    if (rows.size >= MAX_SHOWN) Text("Mostrando las primeras $MAX_SHOWN apariciones.", fontSize = 11.sp, color = Color.Gray)
                    else TextButton(onClick = { more++ }) { Text("Cargar más") }
                }
            }
        }
    }
}
