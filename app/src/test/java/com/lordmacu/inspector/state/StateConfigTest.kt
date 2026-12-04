package com.lordmacu.inspector.state

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StateConfigTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun saveLoadRoundTripDedupAndMax() {
        val dir = tmp.root
        val list = (1..33).map { StateWatch("com.x.S.f$it", initial = it == 1) } + StateWatch("com.x.S.f2")
        assertEquals(1, StateConfigStore.save(dir, "com.app", StateConfig(list)))
        val back = StateConfigStore.load(dir, "com.app").watches
        assertEquals(32, back.size)
        assertEquals(StateWatch("com.x.S.f1", true), back.first())
        java.io.File(dir, "state-com.app.txt").appendText("basura\nfield\tcom.x.Z.a\tmaybe\n")
        assertEquals(32, StateConfigStore.load(dir, "com.app").watches.size)
    }

    @Test fun frameworksFlagRoundTripsAndDefaultsOff() {
        val dir = tmp.root
        assertFalse(StateConfigStore.load(dir, "com.fw").frameworks)
        StateConfigStore.save(dir, "com.fw", StateConfig(listOf(StateWatch("com.x.S.f")), frameworks = true))
        val back = StateConfigStore.load(dir, "com.fw")
        assertTrue(back.frameworks)
        assertEquals(listOf(StateWatch("com.x.S.f")), back.watches)
        StateConfigStore.save(dir, "com.fw", StateConfig(emptyList(), frameworks = false))
        assertFalse(StateConfigStore.load(dir, "com.fw").frameworks)
    }

    @Test fun errorRejectsBadTargets() {
        for (t in listOf("token", "com.x.", "com x.Y.a")) assertNotNull(t, StateWatch(t).error())
        assertNull(StateWatch("com.x.A\$B.*").error())
        assertNull(StateWatch("com.x.Sesion.token").error())
    }
}
