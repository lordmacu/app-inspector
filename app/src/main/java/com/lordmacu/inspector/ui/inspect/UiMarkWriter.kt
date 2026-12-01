package com.lordmacu.inspector.ui.inspect

import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.store.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Marcas de accesibilidad a SQLite fuera del hilo del servicio, en lotes de 250 ms. Canal lleno: descarta y cuenta. */
class UiMarkWriter(
    scope: CoroutineScope,
    private val storeFor: (String) -> SessionStore,
    private val live: () -> Map<String, LiveSession>,
    capacity: Int = 256,
) {
    private class Item(val pkg: String, val sessionId: Long, val mark: UiMark)

    private val channel = Channel<Item>(capacity)
    private val _dropped = MutableStateFlow(0L)
    val dropped: StateFlow<Long> = _dropped

    /** false si [pkg] no tiene sesión viva (no se guarda nada) o si se descartó por canal lleno. */
    fun offer(pkg: String, mark: UiMark): Boolean {
        val s = live()[pkg] ?: return false
        if (channel.trySend(Item(pkg, s.sessionId, mark)).isSuccess) return true
        _dropped.value++
        return false
    }

    init {
        scope.launch {
            while (true) {
                delay(BATCH_MS)
                val batch = ArrayList<Item>()
                while (true) batch += channel.tryReceive().getOrNull() ?: break
                for ((key, items) in batch.groupBy { it.pkg to it.sessionId }) {
                    runCatching { storeFor(key.first).appendMarks(key.second, items.map { it.mark }) }
                }
            }
        }
    }

    private companion object { const val BATCH_MS = 250L }
}
