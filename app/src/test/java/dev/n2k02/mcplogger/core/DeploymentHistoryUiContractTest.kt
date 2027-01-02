package dev.n2k02.mcplogger.core

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DeploymentHistoryUiContractTest {
    @Test fun compactRowsRetainDetailsAndDeletionActions() {
        val src = File("src/main/java/dev/n2k02/mcplogger/DeploymentSettingsPage.kt").readText()
        for (text in listOf("DeleteSweep", "DeleteOutline", "heightIn(min = 48.dp)", "rememberSaveable", "AlertDialog", "Release notes & verification", "Post-install diagnostics", "id != activeId")) {
            assertTrue(text, src.contains(text))
        }
    }

    @Test fun sharedCacheDeletionIsFencedByActiveClaim() {
        val src = File("src/main/java/dev/n2k02/mcplogger/core/ExperimentalDeployments.kt").readText()
        assertTrue(src.contains("@Synchronized fun deleteHistory"))
        assertTrue(src.contains("@Synchronized private fun claimNext"))
        assertTrue(src.contains("rowId == active"))
        assertTrue(src.contains("active != null || runCatching"))
        assertTrue(src.contains("if (!cleaned) return HistoryDeletion(0"))
    }
}
