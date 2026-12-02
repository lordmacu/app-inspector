package com.lordmacu.fixture.api

object Lento {
    @JvmStatic fun dormir(ms: Long): String = try { Thread.sleep(ms); "despierto" } catch (e: InterruptedException) { "interrumpido" }
}
