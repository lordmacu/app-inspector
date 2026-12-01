package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.AgentMessage

data class HookRow(val seq: Long, val hook: AgentMessage.Hook)
