package dev.n2k02.mcplogger

import org.junit.Assert.*
import org.junit.Test

class McpConnectionCardPolicyTest {
    @Test fun onlyExactKnownDomainsIdentifyLegacyProviders() {
        assertEquals(setOf("chatgpt", "claude"), McpConnectionCardPolicy.legacyProviders(
            listOf("chatgpt.com", "chat.openai.com", "CLAUDE.AI", "chatgpt.com.evil.test", "other.test")))
        assertTrue(McpConnectionCardPolicy.legacyProviders(listOf("evil-claude.ai")).isEmpty())
    }
    @Test fun statusNeverClaimsConnectionFromStaleOrLegacyState() {
        val both = setOf("chatgpt", "claude")
        val policy = McpConnectionCardPolicy
        assertEquals("Offline", policy.providerState("chatgpt", false, true, both, both).label)
        assertEquals("Connected", policy.providerState("chatgpt", true, true, both, emptySet()).label)
        assertEquals("Authorized", policy.providerState("chatgpt", true, false, emptySet(), both).label)
        assertEquals("Not recent", policy.providerState("chatgpt", true, true, emptySet(), both).label)
        assertEquals("Not verified", policy.providerState("chatgpt", true, false, both, emptySet()).label)
    }
}
