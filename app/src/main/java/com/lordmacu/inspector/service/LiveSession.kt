package com.lordmacu.inspector.service

data class LiveSession(
    val pkg: String,
    val sessionId: Long,
    val eventCount: Long,
    val dropped: Long,
    val capturing: Boolean,
)
