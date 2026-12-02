package com.lordmacu.inspector.util

import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Mueve [tmp] sobre [target] de forma atómica. En Windows un archivo recién escrito/leído puede quedar
 * bloqueado un instante (antivirus/indexador): se reintenta hasta [attempts] veces solo ante FileSystemException
 * (incluye AccessDeniedException) y luego se relanza. [mover] es inyectable para pruebas.
 */
fun atomicReplace(
    tmp: Path, target: Path, attempts: Int = 5, delayMs: Long = 30,
    mover: (Path, Path) -> Unit = { a, b ->
        Files.move(a, b, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
) {
    var n = 0
    while (true) {
        try { mover(tmp, target); return }
        catch (e: FileSystemException) {
            if (++n >= attempts) throw e
            Thread.sleep(delayMs)
        }
    }
}

/** Escribe [bytes] a un tmp único en el mismo directorio de [target] y lo reemplaza con [atomicReplace]. */
fun writeAtomically(target: File, bytes: ByteArray) {
    target.absoluteFile.parentFile?.mkdirs()
    val tmp = File.createTempFile(target.name + ".", ".tmp", target.absoluteFile.parentFile)
    try {
        tmp.writeBytes(bytes)
        atomicReplace(tmp.toPath(), target.toPath())
    } finally {
        tmp.delete() // no-op si el move tuvo éxito
    }
}
