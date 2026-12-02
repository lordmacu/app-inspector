package com.lordmacu.inspector.mapping

import org.junit.Assert.*
import org.junit.Test

class AsyncHookPlannerTest {
    /** sample.txt extendido con kotlinx.coroutines (sin tocar el archivo: otros tests cuentan sus clases). */
    private val kotlinx = "kotlinx.coroutines.DispatchedTask -> k5.a:\n    void run() -> run\n" +
        "kotlinx.coroutines.scheduling.CoroutineScheduler -> k5.b:\n" +
        "    void dispatch(java.lang.Runnable,kotlinx.coroutines.scheduling.TaskContext,boolean) -> c\n" +
        "kotlinx.coroutines.scheduling.TaskContext -> k5.c:\n" +
        "kotlinx.coroutines.android.HandlerContext -> k5.d:\n    void dispatch(kotlin.coroutines.CoroutineContext,java.lang.Runnable) -> m\n"

    @Test fun withoutMappingRealLines() {
        val p = AsyncHookPlanner.plan(null)
        assertEquals(AsyncHookPlanner.CANDIDATES, p.lines); assertTrue(p.skipped.isEmpty())
        assertEquals(4, p.lines.size)
        assertTrue(p.lines.all { it.split('|')[3] == "async" })
        assertTrue(p.lines.contains("Lkotlinx/coroutines/DispatchedTask;|run|()V|async|async.co.run|this|id"))
    }

    @Test fun withMappingAddsObfuscated() {
        val p = AsyncHookPlanner.plan(deob(sample() + kotlinx))
        // las 4 reales + 3 ofuscadas; la variante (Runnable;ZZ) no está en este mapping, pero la otra firma sí: sin aviso
        assertEquals(p.lines.toString(), 7, p.lines.size); assertTrue(p.skipped.toString(), p.skipped.isEmpty())
        assertTrue(p.lines.contains("Lk5/a;|run|()V|async|async.co.run|this|id"))
        assertTrue(p.lines.contains("Lk5/b;|c|(Ljava/lang/Runnable;Lk5/c;Z)V|async|async.co.post|arg0|"))
        assertTrue(p.lines.contains("Lk5/d;|m|(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V|async|async.co.post|arg1|"))
    }

    @Test fun missingMemberSkipped() {
        val txt = (sample() + kotlinx).replace("    void dispatch(java.lang.Runnable,kotlinx.coroutines.scheduling.TaskContext,boolean) -> c\n", "")
        val p = AsyncHookPlanner.plan(deob(txt))
        // ninguna de las dos firmas de CoroutineScheduler.dispatch: un solo aviso
        assertEquals(listOf("async.co.post: Lkotlinx/coroutines/scheduling/CoroutineScheduler;.dispatch no está en el mapping"), p.skipped)
        assertTrue(p.lines.none { it.startsWith("Lk5/b;") })
        assertEquals(6, p.lines.size)
    }

    @Test fun everyLineIsValid() {
        for (d in listOf(null, deob(sample() + kotlinx))) for (l in AsyncHookPlanner.plan(d).lines) assertTrue(l, HookLine.isValid(l))
    }
}
