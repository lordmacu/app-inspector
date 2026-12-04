package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.FilterSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchConfigWriterTest {
    @Test fun hookIncExcLines() {
        val t = LaunchConfigWriter.text(listOf("La;|m|()V|screen|a.b|this|", "bad\nline"), FilterSet(listOf("com.x."), listOf("a.b.")))
        assertEquals("hook La;|m|()V|screen|a.b|this|\ninc com.x.\nexc a.b.\n", t)
    }

    @Test fun allowInterveneIsALineAndNeverNull() {
        assertEquals("allow intervene\n", LaunchConfigWriter.text(emptyList(), null, true))
        assertEquals("allow intervene\nhook La;|m\n", LaunchConfigWriter.text(listOf("La;|m"), null, true))
        assertNull(LaunchConfigWriter.text(emptyList(), null, false))
    }

    @Test fun nothingToSayIsNull() {
        assertNull(LaunchConfigWriter.text(emptyList(), FilterSet(emptyList(), emptyList())))
        assertNull(LaunchConfigWriter.text(emptyList(), null))
    }

    @Test fun allowCallLine() {
        assertEquals("allow call\n",LaunchConfigWriter.text(emptyList(), null, allowCall = true))
    }
}

class LaunchConfigWriterWatchTest {
    @Test fun watchLinesAreWritten() {
        val t = LaunchConfigWriter.text(emptyList(), null, watches = listOf("La;|x||"))
        assertTrue(t!!, t.contains("watch La;|x||\n"))
    }

    /** I1: con el interruptor de contenedores encendido, el agente arma la categoría state desde VMInit. */
    @Test fun frameworksLineWhenOn() {
        assertEquals("frameworks on\n", LaunchConfigWriter.text(emptyList(), null, frameworks = true))
        assertNull(LaunchConfigWriter.text(emptyList(), null, frameworks = false))
    }
}
