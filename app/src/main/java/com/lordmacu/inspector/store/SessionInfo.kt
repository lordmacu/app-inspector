package com.lordmacu.inspector.store

data class SessionInfo(
    val id: Long,
    val name: String,
    val versionName: String,
    val pid: Int,
    val startedAt: Long,
    val endedAt: Long?,
    val eventCount: Long,
    val dropped: Long,
    val hookCount: Long = 0,
    val nativeLibs: String? = null,
    val importedFrom: String? = null,
    val objIndexed: Boolean = true,
)
