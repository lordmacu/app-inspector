package com.lordmacu.fixture.mem

object ConfigTardia {
    @JvmField var VALOR = "tardia"

    init {
        Testigo.clinitTardia = true
        android.util.Log.i("fixture", "clinit-tardia")
    }
}
