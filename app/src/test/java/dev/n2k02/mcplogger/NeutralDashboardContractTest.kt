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

    @Test fun singleManualDeletionRemainsLocalConfirmedAndRefreshesArchive() {
        val issues = code("LocalIssuesScreen.kt")
        val archive = code("core/IncidentArchive.kt")
        assertTrue(issues.contains("onDelete={if(!deleting)deleteTarget=DeleteTarget(id"))
        assertTrue(issues.contains("deleteTarget?.let { target ->"))
        assertTrue(issues.contains("val id=target.id"))
        assertTrue(issues.contains("title={Text(\"Delete saved report?\")}"))
        assertTrue(issues.contains("Text(\"Delete permanently\""))
        assertTrue(issues.contains("dismissButton={TextButton(onClick={deleteTarget=null}){Text(\"Cancel\")}}"))
        assertTrue(issues.contains("withContext(Dispatchers.IO){archive.localDelete(id)}"))
        assertTrue(issues.contains("refresh++"))
        assertTrue(issues.contains("Delete not confirmed"))
        assertFalse(issues.contains("archive.clearOwned()"))
        val single = archive.substringAfter("fun localDelete(id:String)").substringBefore("@Synchronized fun read(")
        assertTrue(single.contains("require(idPattern.matches(id))"))
        assertTrue(single.contains("retire(s,listOf(record))"))
        assertTrue(single.contains("persist(s,verifyReadback=true)"))
        assertFalse(single.contains("prune("))
        val dir = listOf(File("app/src/main/java"), File("../app/src/main/java")).first { it.isDirectory }
        val callers = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains(".localDelete(") }.map { it.name }.toList()
        assertEquals(listOf("LocalIssuesScreen.kt"),callers)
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
