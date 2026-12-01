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
        assertEquals(6, p.lines.size)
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
}
