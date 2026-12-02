package com.lordmacu.inspector.daemon

import java.io.File
import com.lordmacu.inspector.util.writeAtomically

class WrapRegistry(private val file: File) {
    @Synchronized fun add(pkg: String) = save(all() + pkg)
    @Synchronized fun remove(pkg: String) = save(all() - pkg)
    @Synchronized fun all(): Set<String> =
        if (file.exists()) file.readLines().map { it.trim() }.filter { PackageGuard.isValidName(it) }.toSet() else emptySet()

    private fun save(set: Set<String>) {
        writeAtomically(file, set.joinToString("") { it + "\n" }.toByteArray())
    }
}
