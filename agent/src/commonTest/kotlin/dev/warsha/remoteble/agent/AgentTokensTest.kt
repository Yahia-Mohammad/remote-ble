package dev.warsha.remoteble.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentTokensTest {

    @Test
    fun aGeneratedTokenIsLongHexAndNeverRepeats() {
        val token = generateAgentToken()
        assertEquals(32, token.length)
        assertTrue(token.all { it in "0123456789abcdef" }, "pairing and typing both need plain hex: $token")
        assertNull(weakTokenReason(token), "the agent must accept the token it generates")
        assertNotEquals(token, generateAgentToken())
    }

    @Test
    fun aTokenShorterThanTheMinimumIsRefusedAndNamesItsField() {
        assertNull(weakTokenReason("a".repeat(MIN_AGENT_TOKEN_LENGTH)))
        assertNotNull(weakTokenReason("a".repeat(MIN_AGENT_TOKEN_LENGTH - 1)))
        val reason = assertNotNull(weakTokenReason("1234", "operator token"))
        assertTrue("operator token" in reason, reason)
    }
}
