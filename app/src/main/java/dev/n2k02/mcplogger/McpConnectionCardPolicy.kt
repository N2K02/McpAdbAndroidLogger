package dev.n2k02.mcplogger

/** Distinguish server-observed activity from a valid legacy OAuth grant. */
internal object McpConnectionCardPolicy {
    data class State(val label: String, val tone: Tone)
    fun legacyProviders(domains: List<String>): Set<String> = domains.mapNotNull {
        when (it.trim().lowercase(java.util.Locale.ROOT)) {
            "chatgpt.com", "chat.openai.com" -> "chatgpt"
            "claude.ai" -> "claude"
            else -> null
        }
    }.toSet()
    fun providerState(provider: String, online: Boolean, cloudOAuth: Boolean,
                      recent: Set<String>, legacy: Set<String>): State = when {
        !online -> State("Offline", Tone.IDLE)
        cloudOAuth && provider in recent -> State("Connected", Tone.GOOD)
        !cloudOAuth && provider in legacy -> State("Authorized", Tone.GOOD)
        cloudOAuth -> State("Not recent", Tone.IDLE)
        else -> State("Not verified", Tone.IDLE)
    }
}
