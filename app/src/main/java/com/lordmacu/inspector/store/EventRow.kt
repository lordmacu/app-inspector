package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.AgentMessage

data class EventRow(val seq: Long, val message: AgentMessage)
