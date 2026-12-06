package com.lordmacu.inspector.capture

/**
 * `call --observe`: recoge las capturas que dispararon DENTRO de una llamada. El agente las manda por el anillo del emisor y
 * el grabador vuelca cada 250 ms, así que hay que esperar a que lleguen a la BD.
 */
object CallObserve {
    const val POLL_MS = 100L
    const val MIN_MS = 800L   // el volcado del grabador (250 ms) + la cola del emisor: con 0 filas aún no se da por terminado antes (medido en emulador: 400 no alcanza)
    const val MAX_MS = 2000L

    class Settled(val rows: List<CaptureRow>, val complete: Boolean)

    /**
     * Sondea [list] (ya filtrada por CALL id, antes del límite) cada [POLL_MS] hasta que no crezca en 2 vueltas seguidas (y pasen [MIN_MS]) o
     * venza [MAX_MS] (complete = false). Si trae [limit] filas es el tope de lectura, no el fin de las capturas: complete = false al instante.
     */
    fun settle(list: () -> List<CaptureRow>, sleep: (Long) -> Unit = Thread::sleep, now: () -> Long = System::currentTimeMillis, limit: Int = Int.MAX_VALUE): Settled {
        val t0 = now()
        var rows = list()
        var stable = 0
        while (true) {
            if (rows.size >= limit) return Settled(rows, false)
            if (stable >= 2 && now() - t0 >= MIN_MS) return Settled(rows, true)
            if (now() - t0 >= MAX_MS) return Settled(rows, false)
            sleep(POLL_MS)
            val next = list()
            stable = if (next.size == rows.size) stable + 1 else 0
            rows = next
        }
    }
}
