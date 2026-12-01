package com.lordmacu.fixture.flow

object Pipeline {
    fun run(input: String): String {
        val out = Steps.render(Steps.transform(Steps.parse(input), 3))
        try {
            Boom.fail()
        } catch (e: IllegalStateException) {
            // esperado: el e2e traza esta excepción
        }
        return out
    }
}
