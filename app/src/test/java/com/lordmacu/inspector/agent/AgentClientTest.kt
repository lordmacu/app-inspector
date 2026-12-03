package com.lordmacu.inspector.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentClientTest {
    @Test fun peerMatchesComparesFullUid() {
        assertTrue(AgentClient.peerMatches(10123, 10123))
        assertFalse(AgentClient.peerMatches(10123, 10124))
        assertFalse(AgentClient.peerMatches(10123, 1010123)) // otro usuario, mismo appId
    }
}
