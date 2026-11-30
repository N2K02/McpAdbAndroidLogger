package dev.n2k02.mcplogger.adb

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ConnectionBackendTest {
    @Test fun explicitChoiceAndDefaultSuggestion() {
        assertNull(ConnectionBackend.fromStored(null))
        assertNull(ConnectionBackend.fromStored("legacy"))
        assertEquals(ConnectionBackend.ADB, ConnectionBackend.initialSuggestion())
        assertEquals(ConnectionBackend.ADB, ConnectionBackend.fromStored("ADB"))
        assertEquals(ConnectionBackend.SHIZUKU, ConnectionBackend.fromStored("SHIZUKU"))
    }
    private fun source(path: String): String {
        val root = listOf(File("app"), File("../app")).first { it.isDirectory }
        return root.resolve("src/main/java/dev/n2k02/mcplogger/$path").readText()
    }
    @Test fun selectionRoutesAndRetiresBothSessionsBeforeSaving() {
        val transport = source("adb/AdbTransport.kt")
        assertTrue(transport.contains("ConnectionBackend.ADB ->"))
        assertTrue(transport.contains("ConnectionBackend.SHIZUKU ->"))
        assertTrue(transport.contains("null -> error"))
        val switch = source("adb/AdbCoordinator.kt").substringAfter("suspend fun select(").substringBefore("fun autoStart(")
        assertTrue(switch.indexOf("SharedAdbHostAdapter.shutdown()") in 0 until switch.indexOf("ConnectionBackend.save"))
        assertTrue(switch.indexOf("ShizukuHostAdapter.shutdown()") in 0 until switch.indexOf("ConnectionBackend.save"))
        assertTrue(switch.contains("mcpToolsInFlight"))
    }
    @Test fun localAdbSharedScreensAndPairingReaderAreReused() {
        val ui = source("ConnectionSettingsPage.kt")
        assertTrue(ui.contains("AdbConnectionSettingsPage(adb, accessibilityEnabled, openAccessibility)"))
        assertTrue(ui.contains("AdbHomeSetupPage(adb, accessibilityEnabled, openAccessibility)"))
        val adapter = source("adb/SharedAdbHostAdapter.kt")
        assertTrue(adapter.contains("LibAdbWire"))
        assertTrue(adapter.contains("AdbOption.RESTORE_AFTER_RESTART"))
        assertTrue(adapter.contains("restore_attempt_boot"))
        val reader = source("adb/PairingAccessibilityService.kt")
        assertTrue(reader.contains("ConnectionBackend.ADB"))
        assertTrue(reader.contains("SharedAdbPairingAccessibilityService"))
    }
}
