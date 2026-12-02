package com.lordmacu.inspector

import org.junit.Assume

/** Las aserciones de tiempo real solo corren con -Dinspector.perf=true (flaky con varios Gradle en paralelo). */
object PerfGate {
    val on: Boolean = System.getProperty("inspector.perf") == "true"
    fun require() = Assume.assumeTrue("rendimiento: usa -Dinspector.perf=true", on)
}
