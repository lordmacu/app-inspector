package com.lordmacu.fixture

import com.lordmacu.fixture.flow.Pipeline
import org.junit.Assert.assertEquals
import org.junit.Test

class PipelineTest {
    @Test fun runUppercasesAndAddsBangs() = assertEquals("HOLA!!!", Pipeline.run("hola"))
}
