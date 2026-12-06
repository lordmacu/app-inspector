package com.lordmacu.fixture.crypto

import java.util.concurrent.CountDownLatch

/** Escenario crypto-ops: dos hilos firman a la vez (hmac "alfa" + sha256 en uno, hmac "beta" en el otro): 3 operaciones intercaladas. */
object CryptoScenario {
    fun run(log: (String) -> Unit) {
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val work = listOf<() -> Unit>(
            { Firma.hmac("alfa-mensaje"); Firma.sha256("uno-dos-tres".toByteArray()) },
            { Firma.hmac("beta-mensaje-largo") },
        )
        work.forEachIndexed { i, w ->
            Thread({ start.await(); w(); done.countDown() }, "fx-crypto-$i").start()
        }
        start.countDown()
        done.await()
        log("crypto-ops listo")
    }
}
