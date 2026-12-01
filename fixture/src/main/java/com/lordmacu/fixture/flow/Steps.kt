package com.lordmacu.fixture.flow

object Steps {
    fun parse(s: String): Token = Token(s)
    fun transform(t: Token, n: Int): Token = Token(t.text.uppercase() + "!".repeat(n))
    fun render(t: Token): String = t.text
}
