package com.lordmacu.fixture.mem

object Generador {
    /** Crea [total] burbujas repartidas en ~[durMs] ms; cada una se entrega a [sink] y se descarta. Devuelve ms reales. */
    fun crear(total: Int = 20_000, durMs: Long = 2000, sink: (Burbuja) -> Unit = {}): Long {
        val t0 = System.nanoTime()
        val lote = 200
        val pausa = if (durMs > 0) durMs * lote / total else 0L
        for (i in 1..total) {
            sink(Burbuja(ByteArray(256)))
            if (pausa > 0 && i % lote == 0) Thread.sleep(pausa)
        }
        return (System.nanoTime() - t0) / 1_000_000
    }
}
