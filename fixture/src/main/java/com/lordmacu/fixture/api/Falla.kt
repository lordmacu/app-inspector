package com.lordmacu.fixture.api

object Falla {
    // Retorno Unit (descriptor ()V) a propósito: con `Nothing` el descriptor sería ()Ljava/lang/Void; y no casaría con `lanzar ()V`.
    @JvmStatic fun lanzar() { throw IllegalStateException("fx-call-boom") }
}
