package com.lordmacu.inspector.ui.bubble

import android.util.Log
import com.lordmacu.inspector.net.HookToNetChunk
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val EV_WINDOW = 500
private const val EV_POLL_MS = 300L

/** Une filas nuevas a la ventana de eventos (tope [window]); excluye la categoría de red. */
internal fun mergeEventWindow(
    current: List<HookRow>, page: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>, window: Int = EV_WINDOW,
): List<HookRow> {
    val fresh = page.filter { defs[it.hook.hookId]?.category != HookToNetChunk.CATEGORY }
    return if (fresh.isEmpty()) current else (current + fresh).takeLast(window)
}

/** Eventos ligeros (todo menos `net`) paginados desde la sesión; ventana de las últimas [EV_WINDOW]. */
internal class EventsFeed(private val store: SessionStore, private val sessionId: Long) {
    private var lastSeq = 0L
    val rows = MutableStateFlow<List<HookRow>>(emptyList())
    val defs = MutableStateFlow<Map<Int, AgentMessage.HookDef>>(emptyMap())
    val threads = MutableStateFlow<Map<Int, String>>(emptyMap())
    val category = MutableStateFlow<String?>(null)
    val follow = MutableStateFlow(true)
    private var loadedCategory: String? = null

    suspend fun run() = withContext(Dispatchers.IO) {
        while (isActive) {
            if (follow.value) {
                try {
                    pollOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Inspector", "eventos: lectura de ganchos", e)
                }
            }
            delay(EV_POLL_MS)
        }
    }

    private fun pollOnce() {
        val cat = category.value
        if (cat != loadedCategory) { loadedCategory = cat; lastSeq = 0L; rows.value = emptyList() }
        while (true) {
            val page = store.hooks(sessionId, lastSeq, EV_WINDOW, cat)
            if (page.isEmpty()) return
            if (page.any { it.hook.hookId !in defs.value }) defs.value = store.hookDefs(sessionId)
            if (page.any { it.hook.tid !in threads.value }) threads.value = store.threads(sessionId)
            rows.value = mergeEventWindow(rows.value, page, defs.value)
            lastSeq = page.last().seq
            if (page.size < EV_WINDOW) return
        }
    }
}
