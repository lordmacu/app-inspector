package com.lordmacu.inspector.wire

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeLibsJsonTest {
    @Test fun roundTrip() {
        val libs = listOf(NativeLib(3, "libcronet_fx.so", "/data/app/x/libcronet_fx.so"), NativeLib(99, "q", "/p"))
        assertEquals(libs, NativeLibsJson.decode(NativeLibsJson.encode(libs)))
    }

    @Test fun nullAndCorruptAreEmpty() {
        assertEquals(emptyList<NativeLib>(), NativeLibsJson.decode(null))
        assertEquals(emptyList<NativeLib>(), NativeLibsJson.decode("{no json"))
        assertEquals(emptyList<NativeLib>(), NativeLibsJson.decode("[{\"kind\":\"x\"}]"))
    }
}
