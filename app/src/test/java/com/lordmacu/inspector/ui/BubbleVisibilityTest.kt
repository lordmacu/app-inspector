package com.lordmacu.inspector.ui

import com.lordmacu.inspector.ui.bubble.shouldShowBubble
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
}
