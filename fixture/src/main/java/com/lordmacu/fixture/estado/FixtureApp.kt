package com.lordmacu.fixture.estado

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow

// Escrituras tempranas para el e2e de estado: ocurren en Application.onCreate, antes de cualquier actividad.
class FixtureApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Config.modo = "fx-app"
        // Fase 2 (I1): un contenedor escrito antes de que conecte la PC; el valor del constructor no cuenta, solo el setValue.
        val temprano = MutableStateFlow("")
        temprano.value = "fx-app"
        EstadoScenario.retenidos = listOf(temprano)
        com.lordmacu.fixture.firma.Firma.alArrancar()
    }
}
