package com.lordmacu.fixture.colision.dos

class Firma {
    fun mkSumStrings(a: String, b: String): Long = (a.length + b.length).toLong() + a.hashCode()
}
