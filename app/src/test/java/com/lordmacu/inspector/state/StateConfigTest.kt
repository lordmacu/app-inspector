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

    @Test fun nativeSpecKeyNormalizes() {
        assertEquals("LibX.so+0x10", NativeSpec.key("LibX.so+0x0010"))
        assertEquals("0x7f12", NativeSpec.key("0x00007f12"))
        assertNull(NativeSpec.key("libx.so"))
        assertNull(NativeSpec.key("0xzz"))
        assertEquals("libx.so" to 0x10L, NativeSpec.parse("libx.so+0x10"))
        assertEquals("" to -0x8FFFFF000L, NativeSpec.parse("0xfffffff700001000"))
    }

    @Test fun nativeWatchesRoundTripAndValidate() {
        val l = listOf(StateWatch("libx.so+0x10", kind = "hw", len = 4), StateWatch("0x7f12", kind = "poll", len = 64, periodMs = 100), StateWatch("com.x.S.f"))
        StateConfigStore.save(tmp.root, "com.n", StateConfig(l))
        assertEquals(l, StateConfigStore.load(tmp.root, "com.n").watches)
        assertTrue(java.io.File(tmp.root, "state-com.n.txt").readLines().contains("native	0x7f12	64	poll	100"))
        assertNull(l[0].error()); assertNull(l[1].error())
        assertNotNull(StateWatch("libx.so+0x10", kind = "hw", len = 3).error())
        assertNotNull(StateWatch("0x7f12", kind = "poll", len = 64, periodMs = 10).error())
        assertNotNull(StateWatch("0x7f12", kind = "poll", len = 5000, periodMs = 100).error())
        assertNotNull(StateWatch("nada", kind = "poll", len = 4, periodMs = 100).error())
    }
}
