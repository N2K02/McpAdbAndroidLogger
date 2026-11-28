package dev.n2k02.mcplogger.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpConnectorStatusTest {
    @Test fun legacyOrFailedRegistrationCannotShowCloudBadges() {
        for (response in listOf("""{"ok":true,"primary":true}""",
                """{"ok":false,"auth_mode":"worker","connectors":["claude"]}""",
                """{"ok":true,"auth_mode":"legacy","connectors":["chatgpt"]}""")) {
            assertEquals(McpConnectorStatus.unknown, McpConnectorStatus.from(JSONObject(response)))
        }
    }

    @Test fun cloudResponseCanShowNeitherOrEachOrBothKnownProviders() {
        fun status(array: String) = McpConnectorStatus.from(JSONObject(
            """{"ok":true,"auth_mode":"worker","connectors":$array}"""))
        assertEquals(McpConnectorStatus(true, emptySet()), status("[]"))
        assertEquals(setOf("chatgpt"), status("""["chatgpt","other"]""").connected)
        assertEquals(setOf("claude"), status("""["claude","claude"]""").connected)
        assertEquals(setOf("chatgpt", "claude"), status("""["chatgpt","claude"]""").connected)
    }
}
