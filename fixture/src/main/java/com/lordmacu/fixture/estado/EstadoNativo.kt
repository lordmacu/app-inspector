package com.lordmacu.fixture.estado

/**
 * Escenario `estado-nativo`: loguea la dirección de `fx_estado` (libcronet_fx.so) y le escribe 1..50 cada 100 ms.
 * Relanzar el escenario repite las escrituras en la misma dirección: así se arma la vigilancia entre dos corridas.
 */
object EstadoNativo {
    @JvmStatic external fun escribir(n: Int)
    @JvmStatic external fun direccion(): Long

    fun run(log: (String) -> Unit) {
        System.loadLibrary("cronet_fx")
        log("estado-nativo dir=0x" + java.lang.Long.toHexString(direccion()))
        Thread.sleep(500)  // un watchpoint ya armado engancha este hilo nuevo en el próximo rescaneo (≤ 250 ms)
        for (i in 1..50) { escribir(i); Thread.sleep(100) }
        log("scenario-done estado-nativo")
    }
}
