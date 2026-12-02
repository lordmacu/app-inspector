package com.lordmacu.inspector.ui.bubble

import android.util.Log
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.DISABLED_PREFIX
import com.lordmacu.inspector.wire.UNAVAILABLE_PREFIX
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal const val EV_WINDOW = 500
private const val EV_PAGE = 100
private const val EV_POLL_MS = 300L
private const val EV_ENDED_POLL_MS = 1000L

/** Une filas nuevas a la ventana de eventos (tope [window]); excluye la categoría de red. */
internal const val EV_MAX_BYTES = 16L * 1024 * 1024
internal const val EV_BYTES_SHOWN = 4096

/** Recorta los valores BYTES a ~4 KiB para mostrar (se conserva `totalLen`). */
internal fun trimForDisplay(r: HookRow): HookRow {
    if (r.hook.values.none { it is WireValue.Bytes && it.data.size > EV_BYTES_SHOWN }) return r
    return HookRow(r.seq, r.hook.copy(values = r.hook.values.map {
        if (it is WireValue.Bytes && it.data.size > EV_BYTES_SHOWN) WireValue.Bytes(it.data.copyOf(EV_BYTES_SHOWN), it.truncated, it.totalLen) else it
    }))
}

internal fun rowBytes(r: HookRow): Long = 64L + r.hook.values.sumOf {
    when (it) {
        is WireValue.Bytes -> it.data.size.toLong()
        is WireValue.Str -> it.text.length * 2L
        else -> 16L
    }
}

/** Une filas nuevas a la ventana de eventos (tope por conteo [window] y por bytes [maxBytes]); excluye la red. */
internal fun mergeEventWindow(
    current: List<HookRow>, page: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>,
    window: Int = EV_WINDOW, maxBytes: Long = EV_MAX_BYTES,
): List<HookRow> {
    val fresh = page.filter { defs[it.hook.hookId]?.category != HookToNetChunk.CATEGORY }.map(::trimForDisplay)
    if (fresh.isEmpty()) return current
    val joined = current + fresh
    val all = if (fresh.first().seq < (current.lastOrNull()?.seq ?: 0L)) joined.sortedBy { it.seq } else joined
    var out = all.takeLast(window)
    var total = out.sumOf(::rowBytes)
    var drop = 0
    while (total > maxBytes && drop < out.size - 1) { total -= rowBytes(out[drop]); drop++ }
    if (drop > 0) out = out.drop(drop)
    return out
}

/** Nombres (sin prefijo, ordenados) de los ganchos "(no disponible)" de la red ([net] = true) o de los demás. */
internal fun unavailableHooks(defs: Map<Int, AgentMessage.HookDef>, net: Boolean, prefix: String = UNAVAILABLE_PREFIX): List<String> =
    defs.values.filter { it.name.startsWith(prefix) && (it.category == HookToNetChunk.CATEGORY) == net }
        .map { it.name.removePrefix(prefix) }.sorted()

/** Ganchos "(desactivado)" por una opción del agente: no cuentan como no disponibles ni hace falta refrescarlos. */
internal fun disabledHooks(defs: Map<Int, AgentMessage.HookDef>, net: Boolean): List<String> = unavailableHooks(defs, net, DISABLED_PREFIX)

/** Etiqueta en español de una categoría de gancho. */
internal fun categoryLabel(cat: String): String = when (cat) {
    "log" -> "Log"
    "sql" -> "SQL"
    "prefs" -> "Preferencias"
    "intent" -> "Intents"
    "crypto" -> "Cifrado"
    "dex", "dexload" -> "Carga de código"
    "lib" -> "Librerías"
    "exception" -> "Excepciones"
    "net" -> "Red"
    "screen" -> "Pantalla"
    "ui" -> "Interfaz"
    else -> cat
}

/**
 * Feed de Eventos (todo menos `net`), uno por sesión (vive en el BubbleController). Carga inicial = las últimas
 * [EV_WINDOW] filas por `seq DESC` y luego sigue hacia delante; el cursor avanza hasta la última fila examinada.
 * Cambiar de categoría (o reanudar el seguimiento) recarga solo la cola.
 */
internal class EventsFeed(
    private val src: HookSource, private val sessionId: Long, clock: () -> Long = System::currentTimeMillis,
) {
    private val throttle = DefsThrottle(clock)
    private var lastSeq = 0L
    private var loadedCategory: String? = "\u0000"   // centinela: fuerza la primera carga
    private var wasFollowing = true
    private val askedTids = HashSet<Int>()
    val rows = MutableStateFlow<List<HookRow>>(emptyList())
    val defs = MutableStateFlow<Map<Int, AgentMessage.HookDef>>(emptyMap())
    val threads = MutableStateFlow<Map<Int, String>>(emptyMap())
    val category = MutableStateFlow<String?>(null)
    val follow = MutableStateFlow(true)
    val detail = MutableStateFlow<HookRow?>(null)

    private val pending = PendingRows()

    /**
     * Sondea mientras viva. Con la sesión terminada ([finished]) no se detiene: sigue cada [endedMs] (barato: no hay
     * filas nuevas) para que cambiar de categoría o reanudar "Seguir" recargue la cola desde la base.
     */
    suspend fun run(
        finished: () -> Boolean = { false }, pollMs: () -> Long = { EV_POLL_MS }, endedMs: Long = EV_ENDED_POLL_MS,
    ) = withContext(Dispatchers.IO) {
        while (isActive) {
            val last = finished()
            try {
                pollOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Inspector", "eventos: lectura de ganchos", e)
            }
            delay(if (last) endedMs else pollMs())
        }
    }

    private fun wanted(d: AgentMessage.HookDef, cat: String?) =
        d.category != HookToNetChunk.CATEGORY && (cat == null || d.category == cat)

    private fun fetchIds(cat: String?) = defs.value.values.filter { wanted(it, cat) }.map { it.hookId }.toSet()

    suspend fun pollOnce() {
        val cat = category.value
        val fol = follow.value
        if (defs.value.isEmpty()) defs.value = src.defs(sessionId)
        if (cat != loadedCategory || (fol && !wasFollowing)) {
            loadedCategory = cat
            reloadTail(cat)
        }
        wasFollowing = fol
        if (!fol) return
        // Un gancho "(no disponible) X" puede pasar a "X" (otro class loader): se refresca con el mismo freno.
        if ((pending.size > 0 || unavailableHooks(defs.value, net = false).isNotEmpty()) && throttle.due()) {
            defs.value = src.defs(sessionId)
            take(pending.release(defs.value), cat)
        }
        while (true) {
            val fetch = fetchIds(cat)
            val page = src.scan(sessionId, lastSeq, EV_PAGE, fetch, defs.value.keys)
            if (page.scanned == 0) return
            if (page.rows.any { it.hook.hookId !in defs.value } && throttle.due()) defs.value = src.defs(sessionId)
            val d = defs.value
            // Definición aún desconocida: se retiene (acotada) y se reintenta tras el próximo refresco.
            pending.hold(page.rows.filter { it.hook.hookId !in d })
            lastSeq = page.maxSeq
            take(page.rows.filter { it.hook.hookId in d }, cat)
            if (page.scanned < EV_PAGE) return
            yield()
        }
    }

    private fun take(candidates: List<HookRow>, cat: String?) {
        val d = defs.value
        // Sin duplicados: la cola recargada puede incluir filas que luego salen de PendingRows.
        val have = rows.value.mapTo(HashSet()) { it.seq }
        val mine = candidates.filter { r -> r.seq !in have && d[r.hook.hookId]?.let { wanted(it, cat) } == true }
        if (mine.isEmpty()) return
        refreshThreads(mine)
        rows.value = mergeEventWindow(rows.value, mine, d)
    }

    private fun reloadTail(cat: String?) {
        val upTo = src.maxSeq(sessionId)
        val tail = src.tail(sessionId, EV_WINDOW, cat, upTo)
        refreshThreads(tail)
        rows.value = mergeEventWindow(emptyList(), tail, defs.value)
        lastSeq = upTo
    }

    /** Consulta los nombres de hilo solo cuando aparece un tid nunca consultado. */
    private fun refreshThreads(page: List<HookRow>) {
        if (page.any { it.hook.tid !in askedTids }) {
            threads.value = src.threads(sessionId)
            page.forEach { askedTids += it.hook.tid }
        }
    }
}
