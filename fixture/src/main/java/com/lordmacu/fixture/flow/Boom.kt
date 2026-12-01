package com.lordmacu.fixture.flow

object Boom {
    fun fail(): Nothing = throw IllegalStateException("boom")
}
