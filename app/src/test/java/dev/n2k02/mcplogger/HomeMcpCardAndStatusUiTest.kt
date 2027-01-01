package dev.n2k02.mcplogger

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class HomeMcpCardAndStatusUiTest {
    private fun code(name: String): String {
        val p = "app/src/main/java/dev/n2k02/mcplogger/$name"
        return listOf(File(p), File("../$p")).first { it.isFile }.readText()
    }

    @Test fun homeShowsMcpReadCountersWithoutManualLogcat() {
        val home = code("HomeDashboard.kt")
        assertFalse(home.contains("Manual Logcat (Today)"))
        assertTrue(home.contains("MCP activity"))
        assertTrue(home.contains("MCP Logcat reads"))
        assertTrue(home.contains("MonitorState.mcpReadCount.collectAsState()"))
        assertFalse(home.contains("HomeTab.PERFORMANCE"))
        assertFalse(home.contains("HomeTab.CONNECTION"))
    }

    @Test fun homeConnectionIssuesAndMcpActivityLayoutIsCompact() {
        val home = code("HomeDashboard.kt")
        assertTrue(home.contains("Connection status"))
        assertTrue(home.contains("LocalIssuesHomeCard(onIssues)"))
        assertFalse(home.contains("MonitorState.logs.collectAsState()"))
        assertFalse(home.contains("MonitorState.captureStats.collectAsState()"))
        assertTrue(home.contains("HomeConnectionTile(backend?.title"))
        assertTrue(home.contains("HomeConnectionTile(\"MCP\""))
        assertFalse(home.contains("HomeInlineMetric(\"Captured today\""))
        assertTrue(home.contains("HomeInlineMetric(\"MCP Logcat reads\""))
        assertFalse(home.contains("Button(onClick = onLogs"))
        assertFalse(home.contains("Text(\"Manual Logs\""))
        assertFalse(home.contains("onClick = { LogMonitorService.resetHomeStatistics() }"))
        assertFalse(home.contains("HomeStatusCard(Icons.Rounded.Terminal"))
        assertFalse(home.contains("HomeStatusCard(Icons.Rounded.Cloud"))
        assertFalse(home.contains("Text(\"ADB: \""))
    }

    @Test fun mcpResetButtonRemainsIndependent() {
        val home = code("HomeDashboard.kt")
        assertFalse(home.contains("Text(\"Reset Home statistics\")"))
        assertTrue(home.contains("Text(\"Reset MCP statistics\")"))
        assertTrue(home.contains("onClick = { MonitorState.resetMcpHomeStatistics() }"))
        assertFalse(home.contains("onClick = { LogMonitorService.resetHomeStatistics() }"))
        assertTrue(home.contains("MonitorState.mcpReadCount.collectAsState()"))
        assertTrue(home.contains("MonitorState.mcpLastReadAt.collectAsState()"))
    }

    @Test fun tunnelToneMapsStatuses() {
        assertEquals(Tone.GOOD, tunnelTone("Public MCP connected"))
        assertEquals(Tone.BUSY, tunnelTone("Tunnel is reconnecting"))
        assertEquals(Tone.BUSY, tunnelTone("Connecting to Cloudflare..."))
        assertEquals(Tone.BAD, tunnelTone("Tunnel unavailable; local MCP still works"))
        assertEquals(Tone.BAD, tunnelTone("Stopped"))
        assertEquals("A lost connection is not a connecting one", Tone.BAD, tunnelTone("Tunnel disconnected"))
        assertEquals(Tone.BUSY, tunnelTone("Disconnected; reconnecting"))
        assertEquals(Tone.BAD, tunnelTone("Off"))
        assertEquals(Tone.BAD, tunnelTone("Permanent endpoint not configured"))
    }

    @Test fun localAndAdbTones() {
        assertEquals(Tone.GOOD, localMcpTone("Local server running"))
        assertEquals(Tone.IDLE, localMcpTone("Stopped"))
        assertEquals(Tone.BAD, localMcpTone("Port unavailable"))
        assertEquals(Tone.GOOD, adbTone("UID 2000 verified • 127.0.0.1:5555"))
        assertEquals(Tone.BAD, adbTone("Not connected"))
    }

    @Test fun updaterPageKeepsItsOwnLook() {
        val ui = code("LoggerUi.kt")
        val updates = ui.substringAfter("Page.UPDATES -> {").substringBefore("}\n        }")
        assertFalse(updates.contains("CardHeader"))
        assertTrue(updates.contains("N2K02UpdatePage("))
    }
}
