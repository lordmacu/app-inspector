package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.HookLine
import com.lordmacu.inspector.mapping.deob
import org.junit.Assert.*
import org.junit.Test

class StateReturnPlannerTest {
    private fun rw(t: String, sig: String = "") = StateWatch(t, kind = "return", sig = sig)

    @Test fun translatesMethodWithMappingSingleOverload() {
        val d = deob("com.x.Repo -> a.b:\n    java.lang.String cargar() -> c\n")
        val p = StateReturnPlanner.plan(rw("com.x.Repo.cargar@return"), d)
        assertEquals("La/b;|c|()Ljava/lang/String;|stateret|com.x.Repo.cargar@return||ret", p.line)
        assertTrue(p.line!!, HookLine.isValid(p.line!!))
    }

    @Test fun unmappedClassWithSigUsesRealNames() {
        val p = StateReturnPlanner.plan(rw("com.y.Z.leer@return", sig = "()[B"), null)
        assertEquals("Lcom/y/Z;|leer|()[B|stateret|com.y.Z.leer@return||ret", p.line)
        assertTrue(p.line!!, HookLine.isValid(p.line!!))
    }

    @Test fun noSigWithoutMappingAsksForSig() {
        val p = StateReturnPlanner.plan(rw("com.y.Z.leer@return"), null)
        assertNull(p.line)
        assertTrue(p.reason!!, p.reason!!.contains("--sig"))
    }

    @Test fun overloadedMethodNeedsSig() {
        val d = deob("com.x.Repo -> a.b:\n    java.lang.String cargar() -> c\n    java.lang.String cargar(int) -> d\n")
        val p = StateReturnPlanner.plan(rw("com.x.Repo.cargar@return"), d)
        assertNull(p.line)
        assertTrue(p.reason!!, p.reason!!.contains("sobrecargado") && p.reason!!.contains("--sig"))
        // Con la firma, elige la sobrecarga.
        val q = StateReturnPlanner.plan(rw("com.x.Repo.cargar@return", sig = "(I)Ljava/lang/String;"), d)
        assertEquals("La/b;|d|(I)Ljava/lang/String;|stateret|com.x.Repo.cargar@return||ret", q.line)
    }

    @Test fun methodNotInMappingHasReason() {
        val d = deob("com.x.Repo -> a.b:\n    java.lang.String cargar() -> c\n")
        assertNull(StateReturnPlanner.plan(rw("com.x.Repo.otro@return"), d).line)
    }

    @Test fun duplicateRangedLinesOfSameMethodCollapse() {
        // R8 escribe un método con cuerpo inlineado en varias líneas de rango iguales: la misma sobrecarga, no varias.
        // Caso real de la fixture (Repo.cargar en 3 rangos).
        val d = deob("com.x.Repo -> i1.c:\n    0:6:java.lang.String cargar(int):9:9 -> a\n    7:9:java.lang.String cargar(int):10:10 -> a\n    10:19:java.lang.String cargar(int):11:11 -> a\n")
        val p = StateReturnPlanner.plan(rw("com.x.Repo.cargar@return"), d)
        assertEquals("Li1/c;|a|(I)Ljava/lang/String;|stateret|com.x.Repo.cargar@return||ret", p.line)
    }

    @Test fun invalidTargetSurfacesWatchError() =
        assertEquals(StateWatch("com.x.Repo.cargar", kind = "return").error(), StateReturnPlanner.plan(rw("com.x.Repo.cargar"), null).reason)
}
