package com.lordmacu.inspector.ui

import com.lordmacu.inspector.ui.bubble.classPackagePrefix
import com.lordmacu.inspector.ui.bubble.muteLabel
import com.lordmacu.inspector.ui.bubble.shouldShowBubble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleVisibilityTest {
    private val insp = "com.lordmacu.inspector"

    @Test fun enabledForegroundShowsBubble() {
        assertTrue(shouldShowBubble("com.a", setOf("com.a"), insp))
    }

    @Test fun notEnabledForegroundHidesBubble() {
        assertFalse(shouldShowBubble("com.b", setOf("com.a"), insp))
    }

    @Test fun unknownForegroundHidesBubble() {
        assertFalse(shouldShowBubble(null, setOf("com.a"), insp))
    }

    @Test fun inspectorItselfNeverShowsBubble() {
        assertFalse(shouldShowBubble(insp, setOf(insp), insp))
    }

    @Test fun mutePrefixIsPackageWithDotOrExactClass() {
        assertEquals("com.a.", classPackagePrefix("Lcom/a/B\$C;"))
        assertEquals("a;", classPackagePrefix("La;"))
        assertEquals("b.", classPackagePrefix("Lb/a;"))
        assertEquals("Silenciar clase a", muteLabel("a;"))
        assertEquals("Silenciar com.a", muteLabel("com.a."))
    }
}
