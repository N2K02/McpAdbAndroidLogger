package dev.n2k02.mcplogger

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class McpCopyControlsContractTest {
    private fun source() = listOf(
        File("app/src/main/java/dev/n2k02/mcplogger/LoggerUi.kt"),
        File("../app/src/main/java/dev/n2k02/mcplogger/LoggerUi.kt")
    ).first { it.isFile }.readText().substringAfter("private fun BridgePage(")
        .substringBefore("private fun LogsPage(")

    @Test fun allUrlsAndKeysHaveInlineCopyButtons() {
        val ui = source()
        for (label in listOf("Copy permanent MCP URL",
                "Copy MCP client access key")) {
            assertTrue("Missing " + label, ui.contains("contentDescription = \"$label\""))
        }
        assertTrue(ui.contains("trailingIcon = {"))
        assertTrue(ui.contains("copy(\"MCP client access key\", clientToken, sensitive = true)"))
        assertTrue(ui.contains("ClipDescription.EXTRA_IS_SENSITIVE"))
        assertTrue(ui.contains("PasswordVisualTransformation()"))
        assertFalse(ui.contains("if (!aiConnections.cloudOAuth) OutlinedTextField(value = clientToken"))
        assertTrue(ui.contains("original phone's existing MCP client access key"))
    }

    @Test fun configuredServerUrlIsCopyableEvenWithoutAPhoneConnection() {
        val ui = source()
        assertTrue(ui.contains("enabled = !stableUrl.isNullOrBlank()"))
        assertTrue(ui.contains("val stableUrl = StableMcpRelay.publicMcpUrl(context)"))
        assertTrue(ui.contains("copy(\"Permanent MCP URL\", stableUrl.orEmpty())"))
        assertTrue(ui.contains("readOnly = true"))
        assertTrue(ui.contains("Copy device ID"))
        assertTrue(ui.contains("if (showSetup)"))
        assertFalse(ui.contains("BridgeClient.saveClientToken(context, it)"))
    }
}
