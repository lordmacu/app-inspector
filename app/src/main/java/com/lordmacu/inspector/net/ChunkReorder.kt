package com.lordmacu.inspector.net

import java.util.PriorityQueue

/**
 * Reordena por `ts` del agente (CLOCK_MONOTONIC, comparable entre hilos) los fragmentos de cada conexión antes del
 * [ConnectionAssembler]: el agente drena por hilo, así que HEADERS y DATA escritos desde hilos distintos pueden llegar
 * invertidos. Un fragmento se libera cuando el `ts` más nuevo visto lo supera en [windowNs]; empate = orden de llegada.
 * [flush] libera todo (fin de volcado, o inactividad en el feed vivo). [windowNs] = 0 no retiene nada.
 * shortcut: tope [maxHeld] por conexión (libera lo más viejo aunque no haya vencido); subirlo si hay desorden mayor.
 */
class ChunkReorder<T>(
    private val windowNs: Long, private val ts: (T) -> Long, private val conn: (T) -> Long, private val maxHeld: Int = 1024,
) {
    private class Held<T>(val seq: Long, val ts: Long, val item: T)

    private val heaps = HashMap<Long, PriorityQueue<Held<T>>>()
    private var maxTs = Long.MIN_VALUE
    private var seq = 0L

    val pending: Int get() = heaps.values.sumOf { it.size }

    fun offer(item: T): List<T> {
        if (windowNs <= 0) return listOf(item)
        val t = ts(item)
        if (t > maxTs) maxTs = t
        val q = heaps.getOrPut(conn(item)) { PriorityQueue(compareBy<Held<T>>({ it.ts }, { it.seq })) }
        q += Held(seq++, t, item)
        val out = ArrayList<T>()
        val it = heaps.values.iterator()
        while (it.hasNext()) {
            val h = it.next()
            while (h.isNotEmpty() && (maxTs - h.peek().ts >= windowNs || h.size > maxHeld)) out += h.poll().item
            if (h.isEmpty()) it.remove()
        }
        return out
    }

    /** Todo lo retenido, por conexión y en orden de `ts`. */
    fun flush(): List<T> {
        val out = ArrayList<T>()
        for (h in heaps.values) while (h.isNotEmpty()) out += h.poll().item
        heaps.clear()
        return out
    }
}
