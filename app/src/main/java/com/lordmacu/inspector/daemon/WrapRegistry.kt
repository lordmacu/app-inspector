package com.lordmacu.inspector.daemon

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class WrapRegistry(private val file: File) {
    @Synchronized fun add(pkg: String) = save(all() + pkg)
    @Synchronized fun remove(pkg: String) = save(all() - pkg)
    @Synchronized fun all(): Set<String> =
        if (file.exists()) file.readLines().map { it.trim() }.filter { PackageGuard.isValidName(it) }.toSet() else emptySet()

    private fun save(set: Set<String>) {
        file.absoluteFile.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        Files.deleteIfExists(tmp.toPath())
        Files.newOutputStream(tmp.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW)
            .use { o -> o.write(set.joinToString("") { it + "\n" }.toByteArray()) }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
