package com.lordmacu.inspector.service

/**
 * Freno automático: si la tasa de eventos (persistidos + descartados) supera [limitPerSec] durante
 * [sustainMs] seguidos, [sample] devuelve la tasa una sola vez; vuelve a armarse con [rearm].
 */
class AutoBrake(private val limitPerSec: Long = LIMIT_PER_SEC, private val sustainMs: Long = SUSTAIN_MS) {
    private var armed = true
    private var overSince: Long? = null
    private var lastT: Long? = null
    private var lastCount = 0L

    /** [count] es acumulado; devuelve los ev/s si hay que frenar ahora, si no null. */
    @Synchronized
    fun sample(nowMs: Long, count: Long): Long? {
        val pt = lastT
        val pc = lastCount
        lastT = nowMs
        lastCount = count
        if (!armed || pt == null || nowMs <= pt) return null
        val rate = (count - pc) * 1000 / (nowMs - pt)
        if (rate <= limitPerSec) {
            overSince = null
            return null
        }
        val since = overSince ?: pt.also { overSince = it }
        if (nowMs - since < sustainMs) return null
        armed = false
        overSince = null
        return rate
    }

    @Synchronized
    fun rearm() {
        armed = true
        overSince = null
    }

    companion object {
        const val LIMIT_PER_SEC = 3_000L
        const val SUSTAIN_MS = 2_000L

        fun notice(rate: Long) = "Captura pausada automáticamente ($rate ev/s): usa filtros o Silenciar"
    }
}
