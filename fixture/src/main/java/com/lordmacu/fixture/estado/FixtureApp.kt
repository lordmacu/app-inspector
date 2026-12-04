package com.lordmacu.fixture.estado

import android.app.Application

// Escritura temprana para el e2e de estado: ocurre en Application.onCreate, antes de cualquier actividad.
class FixtureApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Config.modo = "fx-app"
    }
}
