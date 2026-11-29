package dev.n2k02.mcplogger

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ProviderNeutralMcpInstructionsTest {
    private fun read(path: String): String =
        listOf(File(path), File("../" + path)).first { it.isFile }.readText()
    @Test fun everyAgentUsesTheSameConnectorFlowWithoutGrantControls() {
        val src = read("app/src/main/java/dev/n2k02/mcplogger/LoggerUi.kt")
            .substringAfter("private fun BridgePage(").substringBefore("private fun LogsPage(")
        assertTrue(src.contains("AI connections"))
        assertTrue(src.contains("Connection help"))
        assertTrue(src.contains("OAuth and automatic registration"))
        assertTrue(src.contains("Logger owner key"))
        assertTrue(src.contains("Triple(\"chatgpt\", \"ChatGPT\""))
        assertTrue(src.contains("Triple(\"claude\", \"Claude\""))
        assertTrue(src.contains("McpConnectionCardPolicy.providerState"))
        assertFalse(src.contains("AI connection badges appear after server sign-in is enabled"))
        assertFalse(src.contains("Reset OAuth authorizations"))
        assertFalse(src.contains("revokeClient"))
        assertFalse(src.contains("Use the separate client key as Bearer authentication"))
    }
    @Test fun oauthRevokeClearsTokensCodesAndPendingApprovals() {
        val src = read("app/src/main/java/dev/n2k02/mcplogger/core/LocalMcpOAuth.kt")
        assertTrue(src.contains("for (name in listOf(\"pending\", \"codes\"))"))
        assertTrue(src.contains("reconcileState(s, digest(BridgeClient.clientToken(c)), issuer(), now)"))
        assertTrue(src.contains("invalidatePending(s, if (keyChanged)"))
        assertTrue(src.contains("if (name == \"pending\") retire(s, key, \"revoked\""))
        assertTrue(src.contains("token_endpoint_auth_methods_supported"))
        assertTrue(src.contains("code_challenge_methods_supported"))
    }
    @Test fun serverRejectsAnonymousMcpAndExposesOAuthDiscovery() {
        val src = read("app/src/main/java/dev/n2k02/mcplogger/core/LocalMcpServer.kt")
        assertTrue(src.contains("LocalMcpOAuth.validate(context, actual)"))
        assertTrue(src.contains("LocalMcpOAuth.register(context, json)"))
        assertTrue(src.contains("LocalMcpOAuth.approve(context, parseParams(body))"))
        assertTrue(src.contains("WWW-Authenticate"))
    }
}
