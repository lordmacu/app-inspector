package com.lordmacu.fixture.screens

import android.util.Log

/** Secuencia declarada del escenario `screens`; cada paso loguea `fx-screen <nombre>`. */
object ScreensScenario {
    val STEPS = listOf("lista", "click-titulo", "click-detalle", "detalle", "aviso", "compose", "inicio")
    val AUTO_STEPS = listOf("detalle/{id}", "pop")

    fun step(name: String) { Log.i("fixture", "fx-screen $name") }
}
