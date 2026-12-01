package com.lordmacu.inspector.ui.bubble

import android.util.Log
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.wire.AgentMessage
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

/** Une filas nuevas a la ventana de eventos (tope [window]); excluye la categoría de red. */
internal fun mergeEventWindow(
    current: List<HookRow>, page: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>, window: Int = EV_WINDOW,
): List<HookRow> {
    val fresh = page.filter { defs[it.hook.hookId]?.category != HookToNetChunk.CATEGORY }
    return if (fresh.isEmpty()) current else (current + fresh).takeLast(window)
}

/** Etiqueta en español de una categoría de gancho. */
internal fun categoryLabel(cat: String): String = when (cat) {
    "log" -> "Log"
    "sql" -> "SQL"
    "prefs" -> "Preferencias"
    "intent" -> "Intents"
    "crypto" -> "Cifrado"
    "dex", "dexload" -> "Carga de código"
    "exception" -> "Excepciones"
    "net" -> "Red"
    else -> cat
}

/**
 * Feed de Eventos (todo menos `net`), uno por sesión (vive en el BubbleController). Carga inicial = las últimas
 * [EV_WINDOW] filas por `seq DESC` y luego sigue hacia delante; el cursor avanza hasta la última fila examinada.
 * Cambiar de categoría (o reanudar el seguimiento) recarga solo la cola.
 */
internal class EventsFeed(private val src: HookSource, private val sessionId: Long) {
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

    suspend fun run() = withContext(Dispatchers.IO) {
        while (isActive) {
            try {
                pollOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Inspector", "eventos: lectura de ganchos", e)
            }
            delay(EV_POLL_MS)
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
        while (true) {
            val fetch = fetchIds(cat)
            val page = src.scan(sessionId, lastSeq, EV_PAGE, fetch, defs.value.keys)
            if (page.scanned == 0) return
            if (page.rows.any { it.hook.hookId !in defs.value }) defs.value = src.defs(sessionId)
            val d = defs.value
            val mine = page.rows.filter { r -> d[r.hook.hookId]?.let { wanted(it, cat) } == true }
            lastSeq = page.maxSeq
            if (mine.isNotEmpty()) {
                refreshThreads(mine)
                rows.value = mergeEventWindow(rows.value, mine, d)
            }
            if (page.scanned < EV_PAGE) return
            yield()
        }
    }

    private fun reloadTail(cat: String?) {
        val upTo = src.maxSeq(sessionId)
        val tail = src.tail(sessionId, EV_WINDOW, fetchIds(cat), upTo)
        refreshThreads(tail)
        rows.value = tail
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
