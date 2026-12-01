package com.lordmacu.inspector.daemon

data class ShellResult(val code: Int, val out: String)

interface Shell {
    fun run(vararg argv: String): ShellResult
}

/** argv directo a ProcessBuilder: nunca pasa por `sh -c`. */
object RealShell : Shell {
    override fun run(vararg argv: String): ShellResult = try {
        val p = ProcessBuilder(*argv).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        ShellResult(p.waitFor(), out)
    } catch (e: java.io.IOException) {
        ShellResult(127, e.message ?: "exec failed")
    }
}
