package dev.n2k02.mcplogger.adb

import android.content.Context
import dev.n2k02.mcplogger.core.MonitorState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object AdbCoordinator {
    val verified = MutableStateFlow(false)
    val switching = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transitions = Mutex()
    private var observer: Job? = null
    private var serviceOwner = false

    @Synchronized fun discover(context: Context) {
        val app = context.applicationContext
        if (switching.value || AdbRecoverySettings.manuallyQuit(app) || serviceOwner) return
        ConnectionBackend.initialize(app)
        when (ConnectionBackend.selected.value) {
            ConnectionBackend.ADB -> {
                SharedAdbHostAdapter.restoreAfterReboot(app)
                val session = SharedAdbHostAdapter.core(app)
                serviceOwner = true
                observer?.cancel()
                observer = scope.launch { session.state.collect { state ->
                    if (!switching.value && !AdbRecoverySettings.manuallyQuit(app) && SharedAdbHostAdapter.current() === session) {
                        if (state.phase == dev.n2k02.adb.core.AdbPhase.STOPPED) synchronized(this@AdbCoordinator) { serviceOwner = false }
                        verified.value = state.connected
                        MonitorState.adb.value = if (state.connected) "UID 2000 verified · ADB" else state.message
                    }
                } }
                session.acquireService()
            }
            ConnectionBackend.SHIZUKU -> {
                val session = ShizukuHostAdapter.core(context.applicationContext)
                serviceOwner = true
                observer?.cancel()
                observer = scope.launch { session.state.collect { state ->
                    if (!switching.value && !AdbRecoverySettings.manuallyQuit(app) && ShizukuHostAdapter.current() === session) {
                        if (state.phase == dev.n2k02.mcplogger.shizuku.ShizukuPhase.STOPPED) synchronized(this@AdbCoordinator) { serviceOwner = false }
                        verified.value = state.connected
                        MonitorState.adb.value = if (state.connected) "UID 2000 verified · Shizuku" else state.message
                    }
                } }
                session.acquireService()
            }
            null -> MonitorState.adb.value = "Choose ADB or Shizuku"
        }
    }

    @Synchronized fun stopDiscovery() {
        observer?.cancel()
        observer = null
        if (serviceOwner) {
            SharedAdbHostAdapter.current()?.releaseService()
            ShizukuHostAdapter.current()?.releaseService()
        }
        serviceOwner = false
    }

    suspend fun connect(context: Context, userInitiated: Boolean = false): Result<Unit> =
        transitions.withLock {
            val app = context.applicationContext
            if (AdbRecoverySettings.manuallyQuit(app) && !userInitiated)
                return@withLock Result.failure(IllegalStateException("Stopped by Quit"))
            if (userInitiated) AdbRecoverySettings.setManuallyQuit(app, false)
            try {
                discover(app)
                val connected = when (ConnectionBackend.selected.value) {
                    ConnectionBackend.ADB -> {
                        val session = SharedAdbHostAdapter.core(app)
                        session.retry(auto = !userInitiated) && session.state.value.connected
                    }
                    ConnectionBackend.SHIZUKU -> {
                        val session = ShizukuHostAdapter.core(context.applicationContext)
                        session.retry(auto = !userInitiated) && session.state.value.connected
                    }
                    null -> false
                }
                if (AdbRecoverySettings.manuallyQuit(app))
                    return@withLock Result.failure(IllegalStateException("Stopped by Quit"))
                verified.value = connected
                if (userInitiated) discover(app)
                check(connected) { "Selected shell is not verified" }
                Result.success(Unit)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { verified.value = false; Result.failure(failure) }
        }

    suspend fun select(context: Context, backend: ConnectionBackend): Boolean = transitions.withLock {
        if (ConnectionBackend.selected.value == backend) return@withLock true
        if (MonitorState.active.value || MonitorState.mcpToolsInFlight.value.isNotEmpty()) return@withLock false
        val app = context.applicationContext
        synchronized(this@AdbCoordinator) { switching.value = true }
        verified.value = false
        MonitorState.adb.value = "Changing connection"
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                stopDiscovery()
                SharedAdbHostAdapter.shutdown()
                ShizukuHostAdapter.shutdown()
                check(ConnectionBackend.save(app, backend)) { "Could not save connection choice" }
                AdbRecoverySettings.setManuallyQuit(app, false)
                if (backend == ConnectionBackend.ADB)
                    app.getSharedPreferences("mcp_logger_native_adb", Context.MODE_PRIVATE)
                        .edit().putBoolean("stopped", false).commit()
            }
        } finally { switching.value = false }
        AdbRecoveryLifecycle.start(app)
        true
    }

    fun autoStart(context: Context) = AdbRecoverySettings.startOnBoot(context)

    suspend fun quit() = transitions.withLock {
        synchronized(this@AdbCoordinator) { switching.value = true }
        try {
            stopDiscovery()
            SharedAdbHostAdapter.shutdown()
            ShizukuHostAdapter.shutdown()
            scope.coroutineContext.cancelChildren()
            verified.value = false
            MonitorState.adb.value = "Stopped"
        } finally { switching.value = false }
    }
}
