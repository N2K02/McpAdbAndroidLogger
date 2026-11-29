package dev.n2k02.mcplogger.core

import org.json.JSONObject

/** Public relay state observed on an authenticated device registration response. */
internal data class McpConnectorStatus(val cloudOAuth: Boolean, val connected: Set<String>) {
    companion object {
        val unknown = McpConnectorStatus(false, emptySet())

        fun from(json: JSONObject): McpConnectorStatus {
            if (!json.optBoolean("ok", false) || json.optString("auth_mode") != "worker") return unknown
            val items = json.optJSONArray("connectors")
            val connected = (0 until (items?.length() ?: 0)).mapNotNull { index ->
                items?.optString(index)?.takeIf { it == "chatgpt" || it == "claude" }
            }.toSet()
            return McpConnectorStatus(true, connected)
        }
    }
}
