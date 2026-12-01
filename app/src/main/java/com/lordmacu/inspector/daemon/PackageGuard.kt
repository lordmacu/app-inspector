package com.lordmacu.inspector.daemon

object PackageGuard {
    private val RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    fun isValidName(pkg: String): Boolean = RE.matches(pkg)
}
