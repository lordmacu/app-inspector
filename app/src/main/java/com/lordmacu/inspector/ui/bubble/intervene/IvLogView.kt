package com.lordmacu.inspector.ui.bubble.intervene

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.intervene.InterventionException
import com.lordmacu.inspector.store.InterventionStore
import com.lordmacu.inspector.store.IvLogRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOG_KEEP = 300
private const val LOG_PAGE = 200
private const val LOG_POLL_MS = 700L

/** Registro de intervención en vivo (`iv_log`): últimas [LOG_KEEP] filas y las veces que actuó cada regla (acumuladas). */
internal class IvLogFeed(private val store: SessionStore, private val sessionId: Long, private val flushPending: () -> Unit = {}) {
    val rows = MutableStateFlow<List<IvLogRow>>(emptyList())
    val hits = MutableStateFlow<Map<Int, Int>>(emptyMap())
    private var last = 0L
    private val counts = HashMap<Int, Int>()

    /** Bloqueante: IO (la pestaña y el aviso de pausa pueden sondear a la vez). */
    @Synchronized fun poll() {
        runCatching(flushPending)  // el repo escribe el log por lotes: sin esto, los últimos hits no aparecen hasta el próximo
        var all = rows.value
        var changed = false
        while (true) {
            val page = runCatching { InterventionStore.log(store, sessionId, last, LOG_PAGE) }.getOrDefault(emptyList())
            if (page.isEmpty()) break
            last = page.last().seq
            hitCounts(page, counts)
            all = (all + page).takeLast(LOG_KEEP)
            changed = true
            if (page.size < LOG_PAGE) break
        }
        if (changed) { rows.value = all; hits.value = HashMap(counts) }
    }

    suspend fun run() = withContext(Dispatchers.IO) { while (isActive) { poll(); delay(LOG_POLL_MS) } }
}

/** Ejecuta órdenes de intervención fuera de Main (el repositorio escribe en SQLite) y deja el error en español a la vista. */
internal class IvActor(private val scope: CoroutineScope) {
    var message by mutableStateOf<String?>(null)
    private var running by mutableStateOf(0)
    val busy get() = running > 0

    fun run(block: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            synchronized(this) { running++ }
            try { block(); message = null } catch (e: CancellationException) { throw e } catch (e: InterventionException) {
                message = e.message
            } catch (e: Exception) { message = e.message ?: "No se pudo completar la orden" } finally { synchronized(this) { running-- } }
        }
    }
}

@Composable
internal fun IvLogView(feed: IvLogFeed, names: NameResolver, onGoNet: () -> Unit, onGoTrace: () -> Unit) {
    val rows by feed.rows.collectAsState()
    if (rows.isEmpty()) {
        Text("Todavía no pasó nada: aquí verás cada valor devuelto, argumento cambiado y respuesta servida.", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp))
        return
    }
    Column(Modifier.fillMaxSize()) {
        Text("Toca una fila para ir a Red (respuestas servidas) o a la Traza.", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 4.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(rows.asReversed(), key = { it.seq }) { r ->
                Text(
                    ivLogRow(r, names), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp,
                    color = if (r.kind == 8) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).clickable { if (r.kind == 3) onGoNet() else onGoTrace() }.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
    }
}
