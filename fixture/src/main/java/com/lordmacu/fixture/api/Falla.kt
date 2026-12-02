package com.lordmacu.fixture.api

object Falla {
    @JvmStatic fun lanzar(): Nothing = throw IllegalStateException("fx-call-boom")
}
