package com.lordmacu.inspector.service

enum class SessionState { STARTING, RECORDING, ENDED, FAILED }

data class LiveSession(
    val pkg: String,
    val sessionId: Long,
    val eventCount: Long,
    val dropped: Long,
    val capturing: Boolean,
    val state: SessionState = SessionState.RECORDING,
    val error: String? = null,
)
