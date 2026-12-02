package com.lordmacu.fixture.api

object Hilo {
    @JvmStatic fun nombre(): String = Thread.currentThread().name
}
