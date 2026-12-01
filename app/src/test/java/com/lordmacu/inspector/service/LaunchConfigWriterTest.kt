package com.lordmacu.inspector.service

import com.lordmacu.inspector.store.FilterSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LaunchConfigWriterTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writesHookIncExcLines() {
        val f = tmp.root.resolve("launch/com.x.cfg")
        LaunchConfigWriter.write(f, listOf("La;|m|()V|screen|a.b|this|", "bad\nline"), FilterSet(listOf("com.x."), listOf("a.b.")))
        assertEquals("hook La;|m|()V|screen|a.b|this|\ninc com.x.\nexc a.b.\n", f.readText())
        assertFalse(f.resolveSibling("com.x.cfg.tmp").exists())
    }

    @Test fun deletesStaleFileWhenEmpty() {
        val f = tmp.newFile("old.cfg").also { it.writeText("hook x\n") }
        LaunchConfigWriter.write(f, emptyList(), FilterSet(emptyList(), emptyList()))
        assertFalse(f.exists())
        LaunchConfigWriter.write(f, emptyList(), null)  // sin archivo previo: no falla
    }
}
