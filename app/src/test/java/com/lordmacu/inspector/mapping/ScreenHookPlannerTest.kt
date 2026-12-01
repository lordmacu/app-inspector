package com.lordmacu.inspector.mapping

import org.junit.Assert.*
import org.junit.Test

class ScreenHookPlannerTest {
    @Test fun withoutMappingFourRealLines() {
        val p = ScreenHookPlanner.plan(null)
        assertEquals(4, p.lines.size); assertTrue(p.skipped.isEmpty())
        assertTrue(p.lines[0].startsWith("Landroidx/fragment/app/Fragment;|onResume|()V|screen|fragment.resume|this,this.mTag:"))
    }

    @Test fun withMappingAddsObfuscatedLines() {
        val p = ScreenHookPlanner.plan(deob())
        assertEquals(8, p.lines.size); assertTrue(p.skipped.toString(), p.skipped.isEmpty())
        assertTrue(p.lines.contains("Lr1/a;|L|()V|screen|fragment.resume|this,this.a:Ljava/lang/String;,this.b:I|"))
        assertTrue(p.lines.contains("Lr1/a;|M|()V|screen|fragment.pause|this|"))
        assertTrue(p.lines.contains("Ls1/b;|a|(Ls1/c;)V|screen|nav.push|arg0.a:Ls1/d;.a:Ljava/lang/String;,arg0.a:Ls1/d;.b:I|"))
        assertTrue(p.lines.contains("Ls1/b;|b|(Ls1/c;Z)V|screen|nav.pop|arg0.a:Ls1/d;.a:Ljava/lang/String;,arg0.a:Ls1/d;.b:I|"))
    }

    @Test fun missingMemberGoesToSkipped() {
        val p = ScreenHookPlanner.plan(deob(sample().replace("    void onPause() -> M\n", "").replace("    int mFragmentId -> b\n", "")))
        assertEquals(2, p.skipped.size)
        assertTrue(p.skipped.any { it.startsWith("fragment.pause") } && p.skipped.any { it.startsWith("fragment.resume") })
        // FragmentStateManager no está en el mapping (sin renombrar): van sus líneas reales como respaldo
        assertEquals(8, p.lines.size)
        assertTrue(p.lines.any { it.startsWith("Landroidx/fragment/app/FragmentStateManager;|resume|") })
    }

    @Test fun everyLineIsValid() {
        for (d in listOf(null, deob())) for (l in ScreenHookPlanner.plan(d).lines) assertTrue(l, HookLine.isValid(l))
    }

    @Test fun identicalObfuscatedLineIsDeduplicated() {
        val identity = "androidx.fragment.app.Fragment -> androidx.fragment.app.Fragment:\n    void onResume() -> onResume\n    void onPause() -> onPause\n" +
            "    java.lang.String mTag -> mTag\n    int mFragmentId -> mFragmentId\n"
        val p = ScreenHookPlanner.plan(deob(identity))
        assertEquals(4, p.lines.size); assertEquals(p.lines.distinct(), p.lines)
    }

    @Test fun onlyInlinedMethodGoesToSkippedNotToCallerHook() {
        val txt = "androidx.fragment.app.Fragment -> r1.a:\n    1:2:void onResume():10:11 -> x\n    1:2:void performResume():5 -> x\n" +
            "    void onPause() -> M\n    java.lang.String mTag -> a\n    int mFragmentId -> b\n"
        val p = ScreenHookPlanner.plan(deob(txt))
        assertTrue(p.skipped.single().contains("inlineado por R8") && p.skipped.single().startsWith("fragment.resume"))
        assertTrue(p.lines.none { it.contains("|x|") })
        assertTrue(p.lines.any { it.startsWith("Lr1/a;|M|") })
    }

    @Test fun inlinedFragmentHookFallsBackToFragmentStateManager() {
        // Como la fixture release: R8 inlineó Fragment.onResume/onPause en FragmentStateManager.resume/pause.
        val txt = "androidx.fragment.app.Fragment -> r1.a:\n    1:2:void onResume():10:11 -> x\n    1:2:void performResume():5 -> x\n" +
            "    java.lang.String mTag -> a\n    int mFragmentId -> b\n" +
            "androidx.fragment.app.FragmentStateManager -> r1.t:\n    androidx.fragment.app.Fragment mFragment -> c\n" +
            "    1:3:void resume():656:658 -> n\n    1:3:void pause():689:691 -> l\n"
        val p = ScreenHookPlanner.plan(deob(txt))
        assertTrue(p.lines.toString(), p.lines.contains(
            "Lr1/t;|n|()V|screen|fragment.resume|this.c:Lr1/a;,this.c:Lr1/a;.a:Ljava/lang/String;,this.c:Lr1/a;.b:I|"))
        assertTrue(p.lines.contains("Lr1/t;|l|()V|screen|fragment.pause|this.c:Lr1/a;|"))
        assertEquals(2, p.skipped.count { it.startsWith("fragment.") }) // los principales siguen avisados
        assertTrue(p.lines.none { it.startsWith("Landroidx/fragment/app/FragmentStateManager;") })
        for (l in p.lines) assertTrue(l, HookLine.isValid(l))
    }

    @Test fun fallbackThatCannotTranslateIsReported() {
        val txt = "androidx.fragment.app.Fragment -> r1.a:\n    1:2:void onResume():10:11 -> x\n    1:2:void performResume():5 -> x\n" +
            "    void onPause() -> M\n    java.lang.String mTag -> a\n    int mFragmentId -> b\n" +
            "androidx.fragment.app.FragmentStateManager -> r1.t:\n    1:3:void resume():656:658 -> n\n" // sin mFragment
        val p = ScreenHookPlanner.plan(deob(txt))
        assertTrue(p.skipped.toString(), p.skipped.contains("fragment.resume: respaldo FragmentStateManager tampoco disponible"))
        assertTrue(p.lines.none { it.contains("FragmentStateManager") || it.startsWith("Lr1/t;") })
    }

    @Test fun removedClassGoesToSkipped() {
        val p = ScreenHookPlanner.plan(deob("androidx.navigation.NavController\$NavControllerNavigatorState -> R8\$\$REMOVED\$\$CLASS\$\$3:\n"))
        assertEquals(2, p.skipped.size)
        assertTrue(p.skipped.all { it.contains("quitada por R8") })
        assertEquals(4, p.lines.size)
    }
}
