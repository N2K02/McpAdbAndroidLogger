package dev.n2k02.mcplogger.adb

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ConnectionResilienceTest {
    @Test fun pairingTimeoutReflectsDeviceState() {
        assertEquals(true, ConnectionResilience.pairingKept("0\n"))
        assertEquals(false, ConnectionResilience.pairingKept("604800000"))
        assertEquals(false, ConnectionResilience.pairingKept("null"))
        assertNull(ConnectionResilience.pairingKept("permission denied"))
        assertNull(ConnectionResilience.pairingKept(null))
        assertNull(ConnectionResilience.pairingKept("-1"))
    }
    @Test fun usbShieldRequiresVerifiedSetting() {
        assertTrue(ConnectionResilience.usbEnabled("1\n"))
        assertFalse(ConnectionResilience.usbEnabled("0"))
        assertFalse(ConnectionResilience.usbEnabled("permission denied"))
        assertFalse(ConnectionResilience.usbEnabled(null))
    }
    @Test fun pairingOutcomesAndSharedRestoreRecord() {
        assertEquals("/data/local/tmp/localadb-pairing-timeout", PairingTimeout.RECORD)
        assertEquals(PairingTimeout.Outcome.KEPT, PairingTimeout.parse("LOCALADB_PAIRING_KEPT\n"))
        assertEquals(PairingTimeout.Outcome.ALREADY_OFF, PairingTimeout.parse("LOCALADB_PAIRING_ALREADY_OFF"))
        assertEquals(PairingTimeout.Outcome.GIVEN_BACK, PairingTimeout.parse("LOCALADB_PAIRING_GIVEN_BACK"))
        assertEquals(PairingTimeout.Outcome.NOTHING_TO_GIVE_BACK, PairingTimeout.parse("LOCALADB_PAIRING_NOTHING"))
        assertEquals(PairingTimeout.Outcome.FAILED, PairingTimeout.parse("error"))
        assertTrue(PairingTimeout.keepCommand().contains("settings put global adb_allowed_connection_time 0"))
        assertTrue(PairingTimeout.giveBackCommand().contains("settings delete global adb_allowed_connection_time"))
    }
    @Test fun nativeResilienceIsWiredIntoVerifiedShellAndQuit() {
        fun source(path: String) = listOf(File(path), File("../$path")).first { it.isFile }.readText()
        val settings = source("app/src/main/java/dev/n2k02/mcplogger/ConnectionSettingsPage.kt")
        val lifecycle = source("app/src/main/java/dev/n2k02/mcplogger/adb/AdbRecoveryLifecycle.kt")
        val adapter = source("app/src/main/java/dev/n2k02/mcplogger/adb/SharedAdbHostAdapter.kt")
        val policy = source("app/src/main/java/dev/n2k02/mcplogger/adb/ConnectionResilience.kt")
        assertTrue(settings.contains("ConnectionResilienceCard("))
        assertTrue(adapter.contains("ConnectionResilience.onVerifiedShell("))
        assertTrue(lifecycle.contains("ConnectionResilience.syncWatch(app)"))
        assertTrue(lifecycle.contains("ConnectionResilience.cancelWatch("))
        assertTrue(policy.contains("getBoolean(SHIELD, false)"))
        assertTrue(policy.contains("ConnectionBackend.selected.value == ConnectionBackend.ADB"))
        assertTrue(policy.contains("AdbRecoverySettings.manuallyQuit(app)"))
        assertTrue(policy.contains("android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(policy.contains("adb.execVerified("))
        assertTrue(adapter.contains("AdbRecoveryLifecycle.configureWatchdog(app, enabled)"))
    }
}
