package com.lordmacu.inspector.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class A11yKeeperTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Teléfono simulado: la lista de servicios de accesibilidad y el pid del Inspector (0 = no corre). */
    private class Phone(var list: String = "null", var pid: Int = 0) : Shell {
        val puts = mutableListOf<List<String>>()
        override fun run(vararg argv: String): ShellResult {
            val a = argv.toList()
            return when {
                a.take(4) == listOf("settings", "get", "secure", "enabled_accessibility_services") -> ShellResult(0, "$list\n")
                a.take(4) == listOf("settings", "put", "secure", "enabled_accessibility_services") -> { puts += a; list = a[4]; ShellResult(0, "") }
                a.take(3) == listOf("settings", "put", "secure") -> { puts += a; ShellResult(0, "") }
                a == listOf("pidof", "com.lordmacu.inspector") -> if (pid == 0) ShellResult(1, "") else ShellResult(0, "$pid\n")
                else -> ShellResult(127, "?")
            }
        }
    }

    private val me = A11yKeeper.COMPONENT
    private fun keeper(p: Phone) = A11yKeeper(p, tmp.root.resolve("a11y.state"))

    @Test fun reEnablesAfterAForceStopOrReinstallButOnlyIfItWasOn() {
        val p = Phone("other/.Svc:$me", pid = 100)
        val k = keeper(p)
        assertNull(k.tick())                       // encendida: la recuerda con su pid
        p.list = "other/.Svc"; p.pid = 0           // force-stop: Android la quita y el proceso muere
        assertTrue(k.tick()!!.contains("re-encendida"))
        assertEquals("other/.Svc:$me", p.list)     // conserva los demás servicios
        assertTrue(p.puts.any { it == listOf("settings", "put", "secure", "accessibility_enabled", "1") })
        p.pid = 200                                // el sistema la vuelve a enlazar: proceso nuevo
        assertNull(k.tick())
        p.list = "null"; p.pid = 300               // reinstalación (otro pid ya arrancado)
        assertTrue(k.tick()!!.contains("re-encendida"))
        assertEquals(me, p.list)
    }

    @Test fun respectsTheUserTurningItOffWithTheInspectorAlive() {
        val p = Phone(me, pid = 100)
        val k = keeper(p)
        k.tick()
        p.list = "null"                            // el usuario la apaga en Ajustes: el Inspector sigue vivo (mismo pid)
        assertTrue(k.tick()!!.contains("usuario"))
        p.pid = 0                                  // aunque luego muera el proceso, no se re-enciende
        assertNull(k.tick())
        assertEquals("null", p.list)
        assertTrue(p.puts.isEmpty())
        p.list = me; p.pid = 500                   // la vuelve a encender él: se recuerda otra vez
        assertNull(k.tick())
        p.list = "null"; p.pid = 0
        assertTrue(k.tick()!!.contains("re-encendida"))
    }

    @Test fun neverTurnsOnWhatWasNeverOnAndSurvivesADaemonRestart() {
        val p = Phone("null", pid = 0)
        assertNull(keeper(p).tick())
        assertTrue(p.puts.isEmpty())
        p.list = me; p.pid = 100
        keeper(p).tick()                           // daemon viejo: la recuerda
        p.list = "null"; p.pid = 0                 // reinstalación: el daemon se cierra y el módulo lanza otro
        assertTrue(keeper(p).tick()!!.contains("re-encendida"))
    }
}
