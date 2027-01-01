package dev.n2k02.mcplogger

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class ManualUpdaterPermissionContractTest {
    @Test fun onlyExactLibraryWarningIsBaselinedAndAutomaticInstallationStaysUnconfigured() {
        val app = listOf(File("app"), File(".")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(app, "lint-baseline.xml"))
        val issues = doc.getElementsByTagName("issue")
        assertEquals(1, issues.length)
        val issue = issues.item(0) as org.w3c.dom.Element
        assertEquals("NotificationPermission", issue.getAttribute("id"))
        assertEquals("When targeting Android 13 or higher, posting a permission requires holding the POST_NOTIFICATIONS permission (usage from dev.n2k02.updater.AutoUpdateNotification)", issue.getAttribute("message"))
        assertEquals("src/main/AndroidManifest.xml", (issue.getElementsByTagName("location").item(0) as org.w3c.dom.Element).getAttribute("file"))
        val manifest = File(app, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\"android.permission.POST_NOTIFICATIONS\" tools:node=\"remove\""))
        val callers = File(app, "src/main/java").walkTopDown().filter { it.isFile && it.extension in setOf("kt","java") }
            .filter { it.readText().contains(".configureAutoInstall(") }.toList()
        assertTrue("Automatic installation requires a separately proven host admission lease", callers.isEmpty())
    }
}
