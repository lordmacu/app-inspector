package com.lordmacu.inspector.daemon

import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull

class DataDirReaderTest {
    private val tmp = Files.createTempDirectory("dd").toFile()
    private val data = File(tmp, "com.x.app").also { File(it, "shared_prefs").mkdirs(); File(it, "files").mkdirs() }

    @Test fun parsesPrefs() {
        val xml = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="a&quot;b">hola
mundo</string><int name="n" value="-3" /><long name="l" value="9999999999" /><float name="f" value="1.5" />
<boolean name="ok" value="true" /><set name="s"><string>x</string><string>y</string></set></map>"""
        assertEquals("""{"a\"b":"hola\nmundo","n":-3,"l":9999999999,"f":1.5,"ok":true,"s":["x","y"]}""", DataDirReader.prefsXmlToJson(xml))
    }

    @Test fun rejectsDoctype() {
        assertThrows(IllegalArgumentException::class.java) { DataDirReader.prefsXmlToJson("<!DOCTYPE m [<!ENTITY e SYSTEM \"file:///etc/hosts\">]><map><string name=\"a\">&e;</string></map>") }
    }

    @Test fun listsAndReadsPrefsFile() {
        File(data, "shared_prefs/p.xml").writeText("<map><int name=\"n\" value=\"1\"/></map>")
        assertEquals("""{"files":["p"]}""", DataDirReader.prefs(data, "com.x.app", null))
        assertEquals("""{"name":"p","values":{"n":1}}""", DataDirReader.prefs(data, "com.x.app", "p.xml"))
        assertThrows(IllegalArgumentException::class.java) { DataDirReader.prefs(data, "com.x.app", "../x") }
    }

    @Test fun pathLimits() {
        File(data, "files/a.txt").writeText("0123456789")
        File(tmp, "secret.txt").writeText("s3cr3t")
        assertNotNull(DataDirReader.resolve(data, "com.x.app", "files/a.txt"))
        assertNotNull(DataDirReader.resolve(data, "com.x.app", data.path + "/files/a.txt"))
        assertNull(DataDirReader.resolve(data, "com.x.app", "../secret.txt"))
        assertNull(DataDirReader.resolve(data, "com.x.app", "files/../../secret.txt"))
        assertNull(DataDirReader.resolve(data, "com.x.app", "/etc/hosts"))
        assertNull(DataDirReader.resolve(data, "com.x.app", "/data/data/com.other/files/a"))
        assertNull(DataDirReader.resolve(data, "com.x.app", ""))
        // el directorio hermano com.x.app2 comparte prefijo de texto con el data dir
        File(tmp, "com.x.app2").mkdirs(); File(tmp, "com.x.app2/f").writeText("o")
        assertNull(DataDirReader.resolve(data, "com.x.app", "../com.x.app2/f"))
    }

    @Test fun symlinkOutIsRejected() {
        File(tmp, "secret.txt").writeText("s3cr3t")
        val link = File(data, "files/out").toPath()
        try { Files.createSymbolicLink(link, File(tmp, "secret.txt").toPath()) } catch (e: Exception) { return }  // sin permiso de symlink (Windows)
        assertNull(DataDirReader.resolve(data, "com.x.app", "files/out"))
    }

    @Test fun readsByRange() {
        val f = File(data, "files/a.txt").also { it.writeText("0123456789") }
        val c = DataDirReader.read(f, 3, 4)
        assertEquals(10L, c.total); assertEquals("3456", String(c.bytes))
        assertEquals(0, DataDirReader.read(f, 50, 4).bytes.size)
        assertEquals("789", String(DataDirReader.read(f, 7, 999999).bytes))
        assertEquals("3334", DataDirReader.encode("34".toByteArray(), "hex"))
        assertEquals("MzQ=", DataDirReader.encode("34".toByteArray(), "base64"))
    }
}
