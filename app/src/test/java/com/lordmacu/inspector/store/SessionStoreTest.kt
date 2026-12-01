package com.lordmacu.inspector.store

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionStoreTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun valueCodecRoundTripsAllTags() {
        val all = listOf(
            WireValue.Void, WireValue.Null, WireValue.IntV(-5), WireValue.LongV(1L shl 40),
            WireValue.FloatV(1.5f), WireValue.DoubleV(-2.25), WireValue.BoolV(true), WireValue.CharV('ñ'),
            WireValue.Str("hola ✓", true), WireValue.Str("x", false), WireValue.Obj("Lcom/x/Y;", 77),
            WireValue.Arr("[I", 3, 9),
            WireValue.Boxed("Ljava/lang/Integer;", WireValue.Boxed("La;", WireValue.IntV(1))),
            WireValue.Unreadable,
        )
        all.forEach { assertEquals(it, ValueCodec.decode(ValueCodec.encode(it))) }
        assertEquals(all, ValueCodec.decodeList(ValueCodec.encodeList(all)))
    }

    @Test fun encoderMatchesWireReaderForEveryTag() {
        val all = listOf(
            WireValue.Void, WireValue.Null, WireValue.IntV(7), WireValue.LongV(-9L), WireValue.FloatV(0.5f),
            WireValue.DoubleV(3.5), WireValue.BoolV(false), WireValue.CharV('z'), WireValue.Str("é", true),
            WireValue.Obj("Lq;", 1), WireValue.Arr("[B", 2, 3), WireValue.Boxed("Lb;", WireValue.LongV(4)),
            WireValue.Unreadable,
        )
        all.forEach { v ->
            val b = java.nio.ByteBuffer.wrap(ValueCodec.encode(v)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(v, com.lordmacu.inspector.wire.WireDecoder.value(b))
            assertEquals(0, b.remaining())
        }
    }

    @Test fun goldenIntEncoding() {
        assertArrayEquals(byteArrayOf(2, 5, 0, 0, 0), ValueCodec.encode(WireValue.IntV(5)))
    }

    @Test fun sessionLifecycle() {
        val s = SessionStore(ctx, "com.a")
        val id = s.openSession("1.0", 42, 1000)
        val enter = AgentMessage.Enter(1, 2, 0, 4, listOf(WireValue.IntV(5), WireValue.Str("hi", false)))
        val exit = AgentMessage.Exit(2, 2, 0, 4, false, WireValue.BoolV(true))
        s.appendBatch(id, listOf(
            AgentMessage.MethodDef(4, "Lcom/x/Y;", "m", "()V"),
            AgentMessage.ThreadName(2, "main"),
            enter, exit,
        ))
        val ev = s.events(id, 0, 10)
        assertEquals(listOf(1L, 2L), ev.map { it.seq })
        assertEquals(enter, ev[0].message)
        assertEquals(exit, ev[1].message)
        assertEquals(1, s.events(id, 1, 10).size)
        assertEquals(mapOf(4L to AgentMessage.MethodDef(4, "Lcom/x/Y;", "m", "()V")), s.methods(id))
        assertEquals(mapOf(2 to "main"), s.threads(id))
        s.appendBatch(id, listOf(AgentMessage.Exit(3, 2, 0, 4, true, WireValue.Null)))
        assertEquals(3L, s.events(id, 2, 10).single().seq)

        s.closeSession(id, 2000, 7)
        val info = s.sessions().single()
        assertEquals(2000L, info.endedAt)
        assertEquals(7L, info.dropped)
        assertEquals(3L, info.eventCount)
        assertEquals("1.0", info.versionName)
        assertEquals(42, info.pid)

        s.rename(id, "mi sesión")
        assertEquals("mi sesión", s.sessions().single().name)
        s.delete(id)
        assertTrue(s.sessions().isEmpty())
        assertTrue(s.events(id, 0, 10).isEmpty())
    }

    @Test fun perAppFilesAreSeparate() {
        val a = SessionStore(ctx, "com.a")
        val b = SessionStore(ctx, "com.b")
        a.openSession("1", 1, 1)
        assertEquals(1, a.sessions().size)
        assertTrue(b.sessions().isEmpty())
        assertTrue(ctx.getDatabasePath("com.a.db").exists())
        assertTrue(ctx.getDatabasePath("com.b.db").exists())
    }

    @Test fun invalidPackageRejected() {
        assertThrows(IllegalArgumentException::class.java) { SessionStore(ctx, "../evil") }
        assertThrows(IllegalArgumentException::class.java) { SessionStore(ctx, "nodots") }
    }
}
