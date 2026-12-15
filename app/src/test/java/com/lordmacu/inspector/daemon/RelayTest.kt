package com.lordmacu.inspector.daemon

import android.system.ErrnoException
import android.system.OsConstants
import com.lordmacu.inspector.agent.AgentClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** El puente `relay <pid>` del daemon: MLS impide el connectto directo de la app Inspector al agente en Enforcing. */
@RunWith(RobolectricTestRunner::class)
class RelayTest {
    @Test fun relayPidAceptaSoloUnPidPositivo() {
        assertEquals(1234, InspectorDaemon.relayPid("relay 1234"))
        assertEquals(1234, InspectorDaemon.relayPid("relay 1234\r"))
        assertNull(InspectorDaemon.relayPid("relay"))
        assertNull(InspectorDaemon.relayPid("relay 0"))
        assertNull(InspectorDaemon.relayPid("relay -5"))
        assertNull(InspectorDaemon.relayPid("relay abc"))
        assertNull(InspectorDaemon.relayPid("relay 12 34"))
        assertNull(InspectorDaemon.relayPid("launch com.x 1"))
    }

    @Test fun pumpCopiaTodoHastaEof() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        assertEquals(data.size.toLong(), InspectorDaemon.pump(ByteArrayInputStream(data), out))
        assertArrayEquals(data, out.toByteArray())
    }

    @Test fun pumpTerminaSinErrorSiElDestinoSeCierra() {
        val closed = object : java.io.OutputStream() { override fun write(b: Int) = throw IOException("Broken pipe") }
        assertEquals(0L, InspectorDaemon.pump(ByteArrayInputStream(ByteArray(10)), closed))
    }

    @Test fun relayReplyDaElUidDelAgente() {
        assertEquals(10246, AgentClient.parseRelayReply("ok 10246"))
        try { AgentClient.parseRelayReply("err connect"); throw AssertionError("debió fallar") } catch (e: IOException) {
            assertTrue(e.message!!.contains("err connect"))
        }
        try { AgentClient.parseRelayReply("ok x"); throw AssertionError("debió fallar") } catch (_: IOException) { }
    }

    @Test fun permisoDenegadoSeReconocePorErrnoOMensaje() {
        val eacces = IOException("connect failed").apply { initCause(ErrnoException("connect", OsConstants.EACCES)) }
        assertTrue(AgentClient.isPermissionDenied(eacces))
        assertTrue(AgentClient.isPermissionDenied(IOException("connect: Permission denied")))
        assertFalse(AgentClient.isPermissionDenied(IOException("Connection refused")))
    }
}
