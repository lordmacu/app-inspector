package com.lordmacu.inspector.store

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Escapes y escritura atómica para los stores de configuración en texto (una config por línea, campos con tab). */
object ConfigText {
    fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    fun unesc(s: String): String {
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                sb.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> s[i + 1] }); i += 2
            } else { sb.append(ch); i++ }
        }
        return sb.toString()
    }

    @Synchronized
    fun writeAtomic(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File.createTempFile(f.name, ".tmp", f.parentFile)
        tmp.writeText(text)
        try { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }
}
