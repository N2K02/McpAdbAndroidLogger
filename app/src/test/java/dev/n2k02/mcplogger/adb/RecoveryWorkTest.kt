package dev.n2k02.mcplogger.adb

import org.junit.Assert.assertEquals
import org.junit.Test

class RecoveryWorkTest {
    @Test fun quitCancelsWatchdogAndBootRecovery() {
        val cancelled = mutableListOf<String>()
        RecoveryWork.cancelOnShutdown { cancelled.add(it) }
        assertEquals(listOf("mcp-shizuku-watchdog", "adb-boot-recovery"), cancelled)
    }

    @Test fun oneCancellationFailureDoesNotSkipTheOther() {
        val attempted = mutableListOf<String>()
        RecoveryWork.cancelOnShutdown {
            attempted.add(it)
            if (it == "mcp-shizuku-watchdog") error("synthetic scheduler failure")
        }
        assertEquals(listOf("mcp-shizuku-watchdog", "adb-boot-recovery"), attempted)
    }
}
