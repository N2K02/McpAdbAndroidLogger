package dev.n2k02.mcplogger.adb

import dev.n2k02.adb.core.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Exercise the resolved shared AAR, rather than only asserting its version string. */
class SharedAdbStopRegressionTest {
    private class MemoryPrefs : AdbPreferenceStore {
        private val settings = AdbOption.entries.associateWith { it != AdbOption.RESTORE_AFTER_RESTART }
            .toMutableMap()
        var stopped = false
        var tlsPort: Int? = null
        var verifiedTime = 0L
        var authorized = false
        override fun enabled(option: AdbOption) = settings.getValue(option)
        override fun setEnabled(option: AdbOption, enabled: Boolean) { settings[option] = enabled }
        override fun manuallyStopped() = stopped
        override fun setManuallyStopped(stopped: Boolean) { this.stopped = stopped }
        override fun lastTlsPort() = tlsPort
        override fun setLastTlsPort(port: Int) { tlsPort = port }
        override fun lastVerifiedAt() = verifiedTime
        override fun setLastVerifiedAt(timeMs: Long) { verifiedTime = timeMs }
        override fun wasAuthorized() = authorized
        override fun setAuthorized() { authorized = true }
    }
    private class Discovery : AdbDiscovery {
        override val events: Flow<AdbDiscoveredPort> = MutableSharedFlow()
        var started = 0
        var stopped = 0
        var reason: String? = null
        override fun unavailableReason(): String? = reason
        override fun start() { started++ }
        override fun stop() { stopped++ }
    }
    private class LateWire : AdbWire {
        override var connected = false
        override var mode = AdbTransportMode.NONE
        val entering = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstClose = kotlinx.coroutines.CompletableDeferred<Unit>()
        var holdConnect = false
        var holdUid = false
        var cancelUid = false
        var holdPromotion = false
        var uidChecks = 0
        var actions = 0
        var connects = 0
        override suspend fun pair(port: Int, code: String) = true
        override suspend fun connectTls(port: Int): Boolean {
            connects++
            if (holdConnect) { entering.complete(Unit); resume.await() }
            // Simulate a blocking library operation returning success after close.
            connected = true
            mode = AdbTransportMode.WIRELESS_TLS
            return true
        }
        override suspend fun connectTcp() = false
        override suspend fun run(command: String, timeoutMs: Long): String {
            if (command == "id -u") {
                uidChecks++
                if (cancelUid) throw kotlinx.coroutines.CancellationException("synthetic cancelled probe")
                if (holdUid) { entering.complete(Unit); resume.await() }
                return "2000"
            }
            actions++
            return "synthetic output"
        }
        override suspend fun switchToTcp(): Boolean {
            if (holdPromotion) { entering.complete(Unit); resume.await() }
            return true
        }
        override suspend fun switchToUsb() = true
        override suspend fun close() {
            connected = false; mode = AdbTransportMode.NONE
            firstClose.complete(Unit)
        }
    }

    @Test fun stopDuringLateTlsOpenCannotVerifyOrLeaveAConnection() = runBlocking {
        val wire = LateWire().apply { holdConnect = true }
        val prefs = MemoryPrefs().apply { tlsPort = 37000; setEnabled(AdbOption.TCP_5555, false) }
        val core = AdbCore(wire, prefs, Discovery(), listenerAvailable = { false })
        try {
            val retry = async { core.retry() }
            kotlinx.coroutines.withTimeout(5_000) { wire.entering.await() }
            val stop = async { core.stop() }
            kotlinx.coroutines.withTimeout(5_000) { wire.firstClose.await() }
            wire.resume.complete(Unit)
            assertFalse(kotlinx.coroutines.withTimeout(5_000) { retry.await() })
            kotlinx.coroutines.withTimeout(5_000) { stop.await() }
            assertFalse(wire.connected)
            assertEquals(0, wire.uidChecks)
            assertEquals(1, wire.connects)
            assertFalse(prefs.wasAuthorized())
            assertTrue(prefs.manuallyStopped())
            assertEquals(AdbPhase.STOPPED, core.state.value.phase)
        } finally { wire.resume.complete(Unit); core.quit() }
    }

    @Test fun stopWhileUidProofIsPendingBlocksTheUserCommand() = runBlocking {
        val wire = LateWire()
        val prefs = MemoryPrefs().apply { tlsPort = 37000; setEnabled(AdbOption.TCP_5555, false) }
        val core = AdbCore(wire, prefs, Discovery(), listenerAvailable = { false })
        try {
            assertTrue(core.retry())
            wire.holdUid = true
            val command = async { runCatching { core.execVerified("echo synthetic") } }
            kotlinx.coroutines.withTimeout(5_000) { wire.entering.await() }
            val stop = async { core.stop() }
            kotlinx.coroutines.withTimeout(5_000) { wire.firstClose.await() }
            wire.resume.complete(Unit)
            assertTrue(kotlinx.coroutines.withTimeout(5_000) { command.await() }.isFailure)
            kotlinx.coroutines.withTimeout(5_000) { stop.await() }
            assertEquals(0, wire.actions)
            assertFalse(wire.connected)
        } finally { wire.resume.complete(Unit); core.quit() }
    }

    @Test fun idleDisconnectAlsoRetiresLateConnectionWithoutSavingStop() = runBlocking {
        val wire = LateWire().apply { holdConnect = true }
        val prefs = MemoryPrefs().apply { tlsPort = 37000; setEnabled(AdbOption.TCP_5555, false) }
        val core = AdbCore(wire, prefs, Discovery(), listenerAvailable = { false })
        try {
            val retry = async { core.retry() }
            kotlinx.coroutines.withTimeout(5_000) { wire.entering.await() }
            val idle = async { core.disconnectIdle() }
            kotlinx.coroutines.withTimeout(5_000) { wire.firstClose.await() }
            wire.resume.complete(Unit)
            kotlinx.coroutines.withTimeout(5_000) { retry.await(); idle.await() }
            assertFalse(wire.connected)
            assertFalse(prefs.manuallyStopped())
            assertEquals(AdbPhase.IDLE, core.state.value.phase)
        } finally { wire.resume.complete(Unit); core.quit() }
    }
}
