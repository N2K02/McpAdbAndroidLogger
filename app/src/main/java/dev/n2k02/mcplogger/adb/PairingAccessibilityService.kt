package dev.n2k02.mcplogger.adb

import dev.n2k02.adb.core.AdbCore
import dev.n2k02.adb.core.SharedAdbPairingAccessibilityService

/** User-enabled Android Settings pairing reader; inactive in Shizuku mode. */
class PairingAccessibilityService : SharedAdbPairingAccessibilityService() {
    override fun acquireCore(): AdbCore? {
        ConnectionBackend.initialize(applicationContext)
        if (ConnectionBackend.selected.value != ConnectionBackend.ADB ||
            AdbCoordinator.switching.value || AdbRecoverySettings.manuallyQuit(applicationContext)) return null
        return runCatching { SharedAdbHostAdapter.core(applicationContext) }.getOrNull()
    }
}
