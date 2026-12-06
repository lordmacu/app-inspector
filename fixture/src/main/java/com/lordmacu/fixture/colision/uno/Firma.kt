package com.lordmacu.fixture.colision.uno

// Colision de nombres cortos: R8 ofusca uno.Firma y dos.Firma al mismo nombre corto (cada una en su paquete);
// solo dos.Firma declara mkSumStrings. Sirve para probar `capture --declares`.
class Firma {
    fun otro(x: Int): Int = x * 3 + 1
}
