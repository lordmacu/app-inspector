package com.lordmacu.inspector.capture

/**
 * `call --observe`: recoge las capturas que dispararon DENTRO de una llamada. El agente las manda por el anillo del emisor y
 * el grabador vuelca cada 250 ms, así que hay que esperar a que lleguen a la BD.
 */
object CallObserve {
    const val POLL_MS = 100L
    const val MIN_MS = 800L   // el volcado del grabador (250 ms) + la cola del emisor: con 0 filas aún no se da por terminado antes (medido en emulador: 400 no alcanza)
    const val MAX_MS = 2000L
    const val CALL_THREAD = "inspector-call"

    class Settled(val rows: List<CaptureRow>, val complete: Boolean)

    /** Sondea [list] cada [POLL_MS] hasta que no crezca en 2 vueltas seguidas (y pasen [MIN_MS]) o venza [MAX_MS] (complete = false). */
    fun settle(list: () -> List<CaptureRow>, sleep: (Long) -> Unit = Thread::sleep, now: () -> Long = System::currentTimeMillis): Settled {
        val t0 = now()
        var rows = list()
        var stable = 0
        while (true) {
            if (stable >= 2 && now() - t0 >= MIN_MS) return Settled(rows, true)
            if (now() - t0 >= MAX_MS) return Settled(rows, false)
            sleep(POLL_MS)
            val next = list()
            stable = if (next.size == rows.size) stable + 1 else 0
            rows = next
        }
    }

    /**
     * Solo las filas del hilo de la llamada: el pid si fue `--on-main` (tid del hilo principal = pid), o el/los hilos `inspector-call`.
     * Sin ese hilo en [threads] (o sin pid) no se filtra y filtered = false.
     */
    fun filter(rows: List<CaptureRow>, onMain: Boolean, pid: Int?, threads: Map<Int, String>): Pair<List<CaptureRow>, Boolean> {
        val tids = if (onMain) pid?.let { setOf(it) } else threads.filterValues { it == CALL_THREAD }.keys.takeIf { it.isNotEmpty() }
        return if (tids == null) rows to false else rows.filter { it.tid in tids } to true
    }
}
