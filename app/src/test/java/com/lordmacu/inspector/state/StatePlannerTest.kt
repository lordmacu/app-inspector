package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.deob
import org.junit.Assert.*
import org.junit.Test

class StatePlannerTest {
    private val m = "com.x.Sesion -> a.b:\n    java.lang.String token -> a\n"

    @Test fun translatesRealFieldToObfWithType() =
        assertEquals(StateTarget("La/b;", "a", "Ljava/lang/String;"), StatePlanner.plan(StateWatch("com.x.Sesion.token"), deob(m)).target)

    @Test fun starKeepsOnlyClass() =
        assertEquals(StateTarget("La/b;", "*", ""), StatePlanner.plan(StateWatch("com.x.Sesion.*"), deob(m)).target)

    @Test fun unmappedClassUsesRealNames() {
        val t = StatePlanner.plan(StateWatch("com.y.Z.campo"), deob(m)).target!!
        assertEquals(StateTarget("Lcom/y/Z;", "campo", ""), t)
        assertEquals("Lcom/y/Z;|campo||", StatePlanner.cfgLine(t))
    }

    @Test fun mappedClassWithoutFieldIsNotFound() =
        assertEquals(StatePlanner.NOT_FOUND, StatePlanner.plan(StateWatch("com.x.Sesion.otro"), deob(m)).reason)
}
