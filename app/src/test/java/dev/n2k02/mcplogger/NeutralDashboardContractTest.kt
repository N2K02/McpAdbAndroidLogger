package dev.n2k02.mcplogger

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Presentation contracts complement the real signed emulator screenshots. */
class NeutralDashboardContractTest {
    private fun code(name: String): String {
        val p = "app/src/main/java/dev/n2k02/mcplogger/$name"
        return listOf(File(p), File("../$p")).first { it.isFile }.readText()
    }

    @Test fun rootUsesSharedNeutralThemeAndNoNewNavigation() {
        val activity = code("MainActivity.kt")
        val ui = code("LoggerUi.kt")
        assertTrue(activity.contains("N2K02Theme { N2K02DashboardTheme(coolDarkPalette = true)"))
        assertTrue(activity.contains("enableEdgeToEdge()"))
        assertTrue(activity.contains("setAction(LogMonitorService.QUIT)"))
        assertTrue(ui.contains("containerColor = MaterialTheme.colorScheme.background"))
        assertTrue(ui.contains("NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp)"))
        val settings = ui.substringAfter("Page.SETTINGS -> Column(").substringBefore("Page.SHIZUKU -> Column(")
        for (group in listOf("Connection & access", "Diagnostics", "App")) {
            assertTrue(settings.contains("N2K02SettingsGroup(\"$group\")"))
        }
        for (page in listOf("SHIZUKU", "BRIDGE", "LOCAL_ISSUES", "UPDATES")) {
            assertTrue(settings.contains("navigateTo(Page.$page)"))
        }
        assertFalse(settings.contains("navigateTo(Page.LOGS)"))
        assertTrue(ui.contains("N2K02SettingsRow(title = title, subtitle = subtitle, icon = icon, onClick = onClick)"))
        assertTrue(settings.contains("N2K02UpdateBadge(status)"))
    }

    @Test fun homeAndIncidentSummaryStackAtLargeFontAndKeepExistingOperations() {
        val home = code("HomeDashboard.kt")
        val issues = code("LocalIssuesScreen.kt")
        assertTrue(home.contains("LocalDensity.current.fontScale >= 1.3f"))
        assertTrue(home.contains("connection(Modifier.fillMaxWidth())"))
        assertTrue(home.contains("mcp(Modifier.fillMaxWidth())"))
        assertTrue(home.contains("N2K02DashboardMetric("))
        assertTrue(home.contains("HomeBadgePolicy.adb(verified, false)"))
        assertTrue(home.contains("MonitorState.resetMcpHomeStatistics()"))
        assertTrue(issues.contains("N2K02DashboardMetricGrid("))
        assertTrue(issues.contains("IncidentArchiveDevice.setEnabled(app,it)"))
        assertTrue(issues.contains("IncidentArchiveDevice.setPeriodic(app,it)"))
        assertTrue(issues.contains("archive.localDetail(row.getString(\"id\"))"))
        assertTrue(issues.contains("Only a successfully delivered, authenticated review can start the 72-hour grace period"))
    }

    @Test fun severityAndConnectionStatesRemainTruthfulWithCompactAccents() {
        val status = code("StatusUi.kt")
        assertTrue(status.contains("Tone.GOOD -> N2K02DashboardTone.GOOD"))
        assertTrue(status.contains("Tone.BAD -> N2K02DashboardTone.ERROR"))
        assertTrue(status.contains("N2K02DashboardSectionHeader("))
        assertTrue(status.contains("N2K02DashboardStatusChip("))
        val logs = code("LogcatScreen.kt")
        assertTrue(logs.contains("\"F\", \"E\" -> dev.n2k02.theme.N2K02DashboardTone.ERROR"))
        assertTrue(logs.contains("\"W\" -> dev.n2k02.theme.N2K02DashboardTone.WARN"))
        assertTrue(logs.contains("else -> dev.n2k02.theme.N2K02DashboardTone.NEUTRAL"))
        assertTrue(logs.contains("LogSeverity.title(event.level)"))
        assertTrue(logs.contains("LogSeverity.code(event.level)"))
        assertTrue(logs.contains("SensitiveLogRedactor.redact(event.raw)"))
        assertTrue(logs.contains(".heightIn(min = 48.dp)"))
    }
}
