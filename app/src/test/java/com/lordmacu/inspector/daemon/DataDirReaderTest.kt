package com.lordmacu.inspector.daemon

import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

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

    @Test fun binaryPrefsGivesDescriptorNotError() {
        // blob cifrado con nombre .xml (EncryptedSharedPreferences y similares): descriptor, no "err xml-invalido"
        File(data, "shared_prefs/enc.xml").writeBytes(byteArrayOf(0x00, 0x01, 0x7f.toByte(), 0xab.toByte(), 0xcd.toByte()))
        assertEquals(
            """{"name":"enc","kind":"binario","bytes":5,"hexPreview":"00017fabcd"}""",
            DataDirReader.prefs(data, "com.x.app", "enc.xml"))
        // texto que no es XML válido también cae a descriptor
        File(data, "shared_prefs/txt.xml").writeText("no soy xml")
        assertEquals(
            """{"name":"txt","kind":"binario","bytes":10,"hexPreview":"6e6f20736f7920786d6c"}""",
            DataDirReader.prefs(data, "com.x.app", "txt.xml"))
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

    /** Listar prefs no sigue un shared_prefs que sea symlink (el daemon es root: listaría XML de otro directorio). */
    @Test fun prefsListDoesNotFollowSymlinkedDir() {
        val out = File(tmp, "otra").also { it.mkdirs(); File(it, "ajeno.xml").writeText("<map/>") }
        val sp = File(data, "shared_prefs"); sp.deleteRecursively()
        try { Files.createSymbolicLink(sp.toPath(), out.toPath()) } catch (e: Exception) { return }  // sin permiso de symlink (Windows)
        assertEquals("""{"files":[]}""", DataDirReader.prefs(data, "com.x.app", null))
    }

    @Test fun readsByRange() {
        File(data, "files/a.txt").writeText("0123456789")
        fun rd(o: Long, n: Int) = DataDirReader.readFile(data, "com.x.app", "files/a.txt", o, n)
        val c = rd(3, 4)
        assertEquals(10L, c.total); assertEquals("3456", String(c.bytes))
        assertEquals(0, rd(50, 4).bytes.size)
        assertEquals("789", String(rd(7, 999999).bytes))
        assertEquals("3334", DataDirReader.encode("34".toByteArray(), "hex"))
        assertEquals("MzQ=", DataDirReader.encode("34".toByteArray(), "base64"))
    }
}

class DataDirToctouTest {
    private val tmp = Files.createTempDirectory("tt").toFile()
    private val data = File(tmp, "com.x.app").also { File(it, "files/sub").mkdirs(); File(it, "shared_prefs").mkdirs() }
    private val outside = File(tmp, "outside").also { it.mkdirs(); File(it, "secret.txt").writeText("s3cr3t") }

    private fun link(l: File, target: File): Boolean = try { Files.createSymbolicLink(l.toPath(), target.toPath()); true } catch (e: Exception) { false }

    @Test fun finalSymlinkSwappedAfterCheckIsRefused() {
        val f = File(data, "files/a.txt").also { it.writeText("ok") }
        var swapped = false
        val r = runCatching {
            DataDirReader.readFile(data, "com.x.app", "files/a.txt", 0, 100) { f.delete(); swapped = link(f, File(outside, "secret.txt")) }
        }
        if (swapped) { assertTrue(r.isFailure); assertTrue(r.exceptionOrNull() is IllegalArgumentException) }
    }

    @Test fun intermediateSymlinkSwappedAfterCheckIsRefused() {
        File(data, "files/sub/a.txt").writeText("ok")
        var swapped = false
        val r = runCatching {
            DataDirReader.readFile(data, "com.x.app", "files/sub/a.txt", 0, 100) {
                File(data, "files/sub/a.txt").delete(); File(data, "files/sub").delete()
                swapped = link(File(data, "files/sub"), outside); if (swapped) File(outside, "a.txt").writeText("LEAK")
            }
        }
        if (swapped) { assertTrue(r.isFailure); assertTrue(r.exceptionOrNull() is IllegalArgumentException) }
    }

    @Test fun directoryIsNotReadable() {
        assertTrue(runCatching { DataDirReader.readFile(data, "com.x.app", "files", 0, 10) }.isFailure)
    }

    @Test fun floatsAreNeverRawInJson() {
        val j = DataDirReader.prefsXmlToJson("<map><float name=\"a\" value=\".5\"/><double name=\"b\" value=\"1d\"/><float name=\"c\" value=\"+1\"/><float name=\"d\" value=\"NaN\"/><float name=\"e\" value=\"1.1\"/></map>")
        assertEquals("""{"a":0.5,"b":1.0,"c":1.0,"d":"NaN","e":1.1}""", j)
    }
}

class DataDirGateTest {
    private val root = Files.createTempDirectory("gt").toFile()
    private fun pkgDir(p: String) = File(root, p).also { File(it, "files").mkdirs(); File(it, "shared_prefs").mkdirs() }
    private fun d(allow: Set<String>) = InspectorDaemon(DaemonLogicTest.FakeShell(), WrapRegistry(File.createTempFile("wrap", ".txt").also { it.delete() }), { allow }, 10213, dataRoot = root.path)
    private fun hex(s: String) = DataDirReader.stringToHex(s)

    @Test fun gateAndIsolation() {
        File(pkgDir("com.x.a"), "files/a.txt").writeText("0123456789")
        File(pkgDir("com.y.b"), "files/s.txt").writeText("secret")
        val d = d(setOf("com.x.a"))
        assertEquals("ok 10 MzQ1Ng==", d.handle("fread com.x.a 3 4 ${hex("files/a.txt")}", 10213))
        assertEquals("err not-enabled", d.handle("fread com.y.b 0 9 ${hex("files/s.txt")}", 10213))
        assertEquals("err not-enabled", d.handle("prefs com.y.b", 10213))
        assertEquals("err bad-package", d.handle("fread ../x 0 9 ${hex("a")}", 10213))
        assertEquals("err bad-package", d.handle("prefs a/b.c", 10213))
        assertEquals("err no-file", d.handle("fread com.x.a 0 9 ${hex("../com.y.b/files/s.txt")}", 10213))
        assertEquals("err no-file", d.handle("fread com.x.a 0 9 ${hex("/data/data/com.y.b/files/s.txt")}", 10213))
        assertEquals("err denied", d.handle("fread com.x.a 0 9 ${hex("files/a.txt")}", 10999))
        assertEquals("err bad-args", d.handle("fread com.x.a 0 99999999 ${hex("files/a.txt")}", 10213))
    }

    @Test fun prefsListAndParse() {
        File(pkgDir("com.x.a"), "shared_prefs/p.xml").writeText("<map><boolean name=\"b\" value=\"true\"/></map>")
        val d = d(setOf("com.x.a"))
        assertEquals("""ok {"files":["p"]}""", d.handle("prefs com.x.a", 10213))
        assertEquals("""ok {"name":"p","values":{"b":true}}""", d.handle("prefs com.x.a p", 10213))
    }
}
