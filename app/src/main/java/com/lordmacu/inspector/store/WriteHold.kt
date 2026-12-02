package com.lordmacu.inspector.store

/**
 * Tiempo real de retención del bloqueo de escritura: `nanoTime` entre el `beginTransaction` y el `endTransaction` de
 * cada transacción de FONDO (indexador de análisis en [com.lordmacu.inspector.analysis.AnalysisIndexer], `insertRefs`
 * del índice de objetos y los lotes de borrado de [SessionStore]). Proceso-global: el grabador se bloquea mientras
 * CUALQUIER escritor de fondo retiene el bloqueo, así que la regla ("ningún lote retiene > 15 ms, objetivo 10") se mide
 * sobre el escritor y no sobre la carga del host. La puerta real (demo-fase6) lee [snapshot].maxMs por `ctl anaperf`.
 */
object WriteHold {
    const val LIMIT_NS = 15_000_000L
    private const val RING = 8192  // ventana de muestras para el p99 (suficiente para un e2e; en prod da el p99 reciente)
    private val samples = LongArray(RING)
    private var head = 0
    private var filled = 0
    private var maxNs = 0L
    private var over15 = 0L
    private var count = 0L

    @Synchronized fun record(ns: Long) {
        count++
        if (ns > maxNs) maxNs = ns
        if (ns > LIMIT_NS) over15++
        samples[head] = ns
        head = (head + 1) % RING
        if (filled < RING) filled++
    }

    @Synchronized fun reset() {
        head = 0; filled = 0; maxNs = 0; over15 = 0; count = 0
    }

    @Synchronized fun snapshot(): Snapshot {
        val p99 = if (filled == 0) 0L else {
            val a = samples.copyOf(filled); a.sort(); a[(filled - 1) * 99 / 100]
        }
        return Snapshot(maxNs, p99, over15, count)
    }

    data class Snapshot(val maxNs: Long, val p99Ns: Long, val over15: Long, val count: Long) {
        val maxMs get() = maxNs / 1_000_000.0
        val p99Ms get() = p99Ns / 1_000_000.0
    }

    /** Mide y registra el tiempo del bloque (toda la transacción, incluido el `beginTransaction` que toma el bloqueo). */
    inline fun <T> measured(block: () -> T): T {
        val t = System.nanoTime()
        try {
            return block()
        } finally {
            record(System.nanoTime() - t)
        }
    }
}
