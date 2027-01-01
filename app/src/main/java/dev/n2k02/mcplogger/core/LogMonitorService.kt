package dev.n2k02.mcplogger.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.SystemClock
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import dev.n2k02.mcplogger.MainActivity
import dev.n2k02.mcplogger.R
import dev.n2k02.mcplogger.adb.AdbRecoveryLifecycle
import dev.n2k02.mcplogger.adb.AdbRecoverySettings
import dev.n2k02.mcplogger.adb.AdbCoordinator
import dev.n2k02.mcplogger.adb.AdbTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * LogFox-compatible logcat capture. Read-only shell commands; collection is
 * stopped immediately by Quit. Background capture requires foreground notification.
 */
class LogMonitorService : Service() {
    companion object {
        const val START = "dev.n2k02.mcplogger.START"
        const val LOCAL_START = "dev.n2k02.mcplogger.LOCAL_MCP_START"
        const val TUNNEL_RESTART = "dev.n2k02.mcplogger.TUNNEL_RESTART"
        const val STOP = "dev.n2k02.mcplogger.STOP"
        const val CLEAR_DEVICE_LOGCAT = "dev.n2k02.mcplogger.CLEAR_DEVICE_LOGCAT"
        const val LOCAL_STOP = "dev.n2k02.mcplogger.LOCAL_MCP_STOP"
        const val QUIT = "dev.n2k02.mcplogger.QUIT"
        internal val quitLifecycle = QuitLifecycle()
        /** Ends the heartbeat's wait early; several requests at once count as one. */
        private val relayWake = Channel<Unit>(Channel.CONFLATED)
        @Volatile private var screenOpen = false
        /** While the app is open its connection status stays as fresh as before. */
        fun setScreenOpen(open: Boolean) {
            screenOpen = open
            if (open) relayWake.trySend(Unit)
        }
        private val buffer = LogBuffer()
        private val mcpBuffer = LogBuffer()
        private val resetGate = LogcatResetGate()
        private val readLock = Mutex()
        // Guarded by readLock. Read-only diagnostic: one content-free signal when
        // actual capture uses the native parser (also proves minified APK linkage).
        private var nativeParserReported = false
        @Volatile private var incidentContext: android.content.Context? = null
        private const val IDLE_CACHE_MILLIS = 5 * 60_000L
        private val idleHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private val idleCleanup = Runnable {
            if (!MonitorState.active.value) {
                resetGate.reset {
                    buffer.clear(resetDedup = true)
                    MonitorState.logs.value = emptyList()
                    MonitorState.recentLogRequest.value = null
                }
            }
        }
        /** Remote reads keep their rows only for follow-up questions; idle memory goes back. */
        private val mcpIdleCleanup = object : Runnable {
            override fun run() {
                // Never empty the buffer between a running read's add and its snapshot.
                if (!readLock.tryLock()) {
                    idleHandler.postDelayed(this, IDLE_CACHE_MILLIS)
                    return
                }
                try { mcpBuffer.clear(resetDedup = true) } finally { readLock.unlock() }
            }
        }
        private fun scheduleMcpIdleCleanup() {
            idleHandler.removeCallbacks(mcpIdleCleanup)
            idleHandler.postDelayed(mcpIdleCleanup, IDLE_CACHE_MILLIS)
        }
        private fun cancelIdleLogCleanup() = idleHandler.removeCallbacks(idleCleanup)
        private fun scheduleIdleLogCleanup() {
            cancelIdleLogCleanup()
            idleHandler.postDelayed(idleCleanup, IDLE_CACHE_MILLIS)
        }
        private var logDayStart = -1L
        private var mcpDayStart = -1L

        /** Rotate only the private in-memory capture and stats, never Android's logd. */
        private fun rotateDay(now: Long): Boolean {
            val today = LogDayPolicy.dayStart(now)
            if (logDayStart == today) return false
            if (logDayStart >= 0L) {
                resetGate.reset {
                    buffer.clear(resetDedup = true)
                    MonitorState.logs.value = emptyList()
                    MonitorState.recentLogRequest.value = null
                    MonitorState.captureStats.value = LogCaptureStats(dayStartMs = today)
                    MonitorState.logcatMaintenanceStatus.value = "Daily cache rotated; previous-day entries pruned"
                }
            } else {
                // App process may recreate its foreground service without restarting.
                buffer.clear(resetDedup = true)
                mcpBuffer.clear(resetDedup = true)
                MonitorState.logs.value = emptyList()
                MonitorState.recentLogRequest.value = null
                MonitorState.captureStats.value = LogCaptureStats(dayStartMs = today)
            }
            logDayStart = today
            return true
        }
        private val packageListLock = Mutex()
        private var lastPackagesRefreshedAtMs = -1L
        fun snapshot(after: Long = 0, limit: Int = 300) = buffer.snapshot(after, limit)

        /**
         * Android's logd already retains a circular buffer. A foreground MCP
         * connection must NOT poll or stream it: one explicit request runs one
         * bounded "logcat -d", then the shell command completes. The 2,000-entry
         * cache preserves existing MCP cursors and the local Logs viewer, but is
         * never replenished in the background. Opt-in local incident scans use
         * a separate bounded read and only store structured evidence.
         */
        internal suspend fun readOnDemand(origin: LogReadOrigin = LogReadOrigin.MCP,
            options: DiagnosticLogcat.Options? = null,
            commandTimeoutMs: Long = 12000): List<LogEvent> = readLock.withLock {
            if (origin == LogReadOrigin.MANUAL) cancelIdleLogCleanup()
            if (origin == LogReadOrigin.MANUAL) rotateDay(System.currentTimeMillis())
            val readGeneration = resetGate.generation()
            val deviceGeneration = resetGate.deviceGeneration()
            if (origin == LogReadOrigin.MANUAL) {
                MonitorState.logReadOrigin.value = origin
                MonitorState.active.value = true
            }
            try {
                check(AdbCoordinator.verified.value) { "ADB shell UID 2000 is not verified" }
                // Package identities rarely change; avoid invoking PackageManager for
                // every remote MCP log query while keeping an explicit refresh path.
                if (origin == LogReadOrigin.MANUAL ||
                    MonitorState.packageUids.value.isEmpty())
                    refreshInstalledApps(force = false)
                val output = AdbTransport.exec(
                    DiagnosticLogcat.captureCommand(options),
                    timeoutMs = commandTimeoutMs.coerceIn(1000, 12000)
                ).getOrThrow()
                val scannedAt = System.currentTimeMillis()
                val snapshot = LogFoxParser.parseSnapshot(output)
                val rows = snapshot.rows
                incidentContext?.let { context ->
                    runCatching { IncidentArchiveDevice.capture(context,rows,MonitorState.packageUids.value,
                        scannedAt,"existing_logcat_read") }.onFailure {
                        android.util.Log.w("LoggerIncident","Structured incident capture unavailable")
                    }
                }
                if (snapshot.nativeRows > 0 && !nativeParserReported) {
                    nativeParserReported = true
                    android.util.Log.i("LoggerRust", "Native log snapshot parser active")
                }
                val parsed = if (DiagnosticLogcat.keepsEarlierDays(options))
                    LogDayPolicy.untilNow(rows, scannedAt)
                    else LogDayPolicy.recentToday(rows, scannedAt)
                // Serialize manual Clear with the midnight rollover: an in-flight
                // read must never repopulate entries the user explicitly cleared.
                if (origin == LogReadOrigin.MCP) {
                    // Keep every remote query outside the manual viewer, counters
                    // and cache. Preserve MCP cursor IDs in its own bounded buffer.
                    val accepted = resetGate.applyUnlessDeviceCleared(deviceGeneration) {
                        val today = LogDayPolicy.dayStart(scannedAt)
                        if (mcpDayStart != today) {
                            mcpBuffer.clear(resetDedup = true)
                            mcpDayStart = today
                        }
                        mcpBuffer.add(parsed, null, null)
                        MonitorState.registerMcpRead()
                    }
                    scheduleMcpIdleCleanup()
                    if (accepted) mcpBuffer.snapshot(0, 2000) else emptyList()
                } else {
                    val accepted = resetGate.applyIfCurrent(readGeneration) {
                        rotateDay(scannedAt)
                        val newEntries = buffer.add(parsed, null, null)
                        MonitorState.logs.value = buffer.snapshot(0, 2000)
                        val previous = MonitorState.captureStats.value
                        MonitorState.captureStats.value = previous.copy(
                            linesScanned = previous.linesScanned + parsed.size,
                            uniqueCaptured = previous.uniqueCaptured + newEntries.size,
                            scanCycles = previous.scanCycles + 1,
                            lastSuccessAtMillis = System.currentTimeMillis(),
                            lastBatchCaptured = newEntries.size,
                        )
                    }
                    if (accepted) {
                        MonitorState.recentLogRequest.value = RecentLogRequest(
                            origin = LogReadOrigin.MANUAL,
                            tool = "Manual refresh",
                            atMillis = System.currentTimeMillis()
                        )
                        buffer.snapshot(0, 2000)
                    } else emptyList()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (origin == LogReadOrigin.MANUAL) resetGate.applyIfCurrent(readGeneration) {
                    val previous = MonitorState.captureStats.value
                    MonitorState.captureStats.value = previous.copy(
                        readFailures = previous.readFailures + 1
                    )
                }
                MonitorState.error("Logcat: " + (error.message ?: "read failed"))
                throw error
            } finally {
                if (origin == LogReadOrigin.MANUAL) {
                    MonitorState.active.value = false
                    MonitorState.logReadOrigin.value = null
                    scheduleIdleLogCleanup()
                }
            }
        }

        /** Explicit app-list requests force fresh data. Log snapshots reuse a
         *  recent verified UID list to avoid repeated PackageManager shell work. */
        suspend fun refreshInstalledApps(force: Boolean = true): List<String> =
            packageListLock.withLock {
                check(AdbCoordinator.verified.value) { "ADB shell UID 2000 is not verified" }
                val now = SystemClock.elapsedRealtime()
                if (!PackageRefreshPolicy.shouldRefresh(
                        now, lastPackagesRefreshedAtMs,
                        MonitorState.packageUids.value.isNotEmpty(), force)) {
                    return@withLock MonitorState.packages.value
                }
                val output = AdbTransport.exec("pm list packages -3 -U",
                    timeoutMs = 12000).getOrThrow()
                val known = PackageListParser.parse(output)
                MonitorState.packageUids.value = known
                MonitorState.packages.value = known.keys.sorted().take(500)
                lastPackagesRefreshedAtMs = SystemClock.elapsedRealtime()
                MonitorState.packages.value
            }
        /** Clear app-only cached Logcat records; retain Android system buffers. */
        fun clear() = resetGate.reset {
            buffer.clear()
            MonitorState.logs.value = emptyList()
            MonitorState.recentLogRequest.value = null
        }
        /** Home metrics only; ADB and tunnel status always remain truthful. */
        fun resetHomeStatistics() = resetGate.reset {
            MonitorState.captureStats.value = LogCaptureStats(
                dayStartMs = LogDayPolicy.dayStart(System.currentTimeMillis()))
            MonitorState.errors.value = emptyList()
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var tunnelJob: Job? = null
    private var relayHeartbeatJob: Job? = null
    private var localIncidentJob: Job? = null
    private var dailyPruneJob: Job? = null
    private var quitJob: Job? = null
    private var foreground = false
    private val relayHeartbeat = RelayHeartbeat()
    private val networkWatch = DefaultNetworkWatch()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Never restart monitoring or the MCP listener while Quit is closing ADB.
        if (quitJob?.isActive == true) return START_NOT_STICKY
        if (quitLifecycle.quitting && intent?.action != QUIT) return START_NOT_STICKY
        // Sticky recreation or a heartbeat queued before Quit must never reopen it.
        if (intent?.action != QUIT && AdbRecoverySettings.manuallyQuit(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }
        DiagnosticProfileStore.load(applicationContext)
        incidentContext = applicationContext
        // Android may restart a sticky foreground service without the original Intent.
        when (intent?.action ?: LOCAL_START) {
            CLEAR_DEVICE_LOGCAT -> {
                // Local user action only, never callable from remote MCP tools.
                if (!resetGate.beginDeviceClear {
                        MonitorState.clearingDeviceLogcat.value = true
                        MonitorState.logcatMaintenanceStatus.value = "Clearing Android Logcat..."
                    }) return START_STICKY
                scope.launch {
                    var cleared = false
                    var message = "Android Logcat clearing was interrupted"
                    try {
                        ensureForeground()
                        check(AdbCoordinator.verified.value) {
                            "Verify ADB shell UID 2000 first"
                        }
                        check(AdbTransport.exec("id -u", timeoutMs = 5000)
                            .getOrThrow().trim() == "2000") { "ADB shell UID is not 2000" }
                        val result = AdbTransport.exec(DeviceLogcatReset.COMMAND,
                            timeoutMs = 12000).getOrThrow()
                        check(DeviceLogcatReset.succeeded(result)) {
                            "The device rejected logcat -c"
                        }
                        cleared = true
                        message = "All Android Logcat buffers cleared"
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        message = "Device Logcat clear failed: " +
                            (error.message ?: error.javaClass.simpleName)
                    } finally {
                        resetGate.finishDeviceClear {
                            if (cleared) {
                                buffer.clear(resetDedup = true)
                                mcpBuffer.clear(resetDedup = true)
                                MonitorState.logs.value = emptyList()
                                MonitorState.captureStats.value = LogCaptureStats(
                                    dayStartMs = LogDayPolicy.dayStart(System.currentTimeMillis()))
                                MonitorState.errors.value = emptyList()
                            }
                            MonitorState.clearingDeviceLogcat.value = false
                            MonitorState.logcatMaintenanceStatus.value = message
                        }
                    }
                }
                return START_STICKY
            }
            QUIT -> {
                if (quitJob?.isActive == true) return START_NOT_STICKY
                quitLifecycle.beginServiceQuit()
                localIncidentJob?.cancel()
                localIncidentJob = null
                cancelIncidentAlert()
                AdbRecoverySettings.setManuallyQuit(applicationContext, true)
                dailyPruneJob?.cancel()
                dailyPruneJob = null
                stopCapture()
                cancelIdleLogCleanup()
                idleHandler.removeCallbacks(mcpIdleCleanup)
                mcpBuffer.clear(resetDedup = true)
                clear()
                relayHeartbeatJob?.cancel()
                relayHeartbeatJob = null
                tunnelJob?.cancel()
                QuickMcpTunnel.stop()
                tunnelJob = null
                LocalMcpServer.stop()
                AdbRecoveryLifecycle.shutdown(applicationContext)
                MonitorState.quit()
                // Keep the Service alive until ADB socket teardown completes:
                // stopSelf triggers onDestroy, which cancels the Service scope.
                quitJob = scope.launch {
                    try {
                        withContext(NonCancellable) { AdbCoordinator.quit() }
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            quitJob = null
                            if (quitLifecycle.finishQuit()) {
                                // Reopening during asynchronous teardown is a new user action.
                                AdbRecoverySettings.markForegroundOpened(applicationContext)
                                AdbRecoveryLifecycle.start(applicationContext)
                                if (getSharedPreferences("mcp_logger", MODE_PRIVATE)
                                        .getBoolean("mcp_server_enabled", true)) {
                                    onStartCommand(Intent(this@LogMonitorService, LogMonitorService::class.java)
                                        .setAction(LOCAL_START), 0, startId)
                                    return@withContext
                                }
                            }
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            foreground = false
                            MonitorState.foregroundServiceActive.value = false
                            stopSelf()
                        }
                    }
                }
                return START_NOT_STICKY
            }
            STOP -> {
                stopCapture()
                // MCP stays available; only Quit shuts down the server.
                return START_STICKY
            }
            LOCAL_STOP -> {
                // User-requested server stop: tunnel and local MCP go down and stay
                // down (no auto-start on reopen or boot) until Start server is pressed.
                getSharedPreferences("mcp_logger", MODE_PRIVATE).edit()
                    .putBoolean("mcp_server_enabled", false).apply()
                relayHeartbeatJob?.cancel()
                QuickMcpTunnel.stop()
                tunnelJob?.cancel()
                tunnelJob = null
                relayHeartbeatJob?.cancel()
                relayHeartbeatJob = null
                LocalMcpServer.stop()
                if (!MonitorState.active.value) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foreground = false
                    MonitorState.foregroundServiceActive.value = false
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            TUNNEL_RESTART -> {
                getSharedPreferences("mcp_logger", MODE_PRIVATE).edit()
                    .putBoolean("mcp_server_enabled", true).apply()
                ensureForeground()
                val localStarted = LocalMcpServer.start(applicationContext)
                val previousTunnel = tunnelJob
                QuickMcpTunnel.stop()
                previousTunnel?.cancel()
                tunnelJob = scope.launch {
                    // The old supervisor must release its child process first.
                    previousTunnel?.join()
                    delay(1200)
                    if (localStarted) QuickMcpTunnel.start(applicationContext)
                }
                ensureRelayHeartbeat()
            }
            LOCAL_START, START -> {
                ensureDailyPruning()
                // A boot-started foreground service must own ADB recovery even
                // when MainActivity never opens. discover() is idempotent.
                if (!AdbRecoverySettings.manuallyQuit(applicationContext))
                    AdbRecoveryLifecycle.start(applicationContext)
                // Persistent MCP connection must survive leaving the Activity.
                // A manual server stop is distinct from the app-wide Quit.
                val prefs = getSharedPreferences("mcp_logger", MODE_PRIVATE)
                if (intent?.action == LOCAL_START)
                    prefs.edit().putBoolean("mcp_server_enabled", true).apply()
                val shouldHost = prefs.getBoolean("mcp_server_enabled", true) &&
                    !prefs.getBoolean("manual_quit", false)
                if (shouldHost) {
                    ensureForeground()
                    val started = LocalMcpServer.start(applicationContext)
                    if (started && tunnelJob?.isActive != true) {
                        tunnelJob = scope.launch { QuickMcpTunnel.start(applicationContext) }
                    }
                    // Even a failed listener or an unexpectedly exited supervisor must recover.
                    ensureRelayHeartbeat()
                }
                if (intent?.action == START) {
                    ensureForeground()
                    startCapture()
                }
                if (!shouldHost && intent?.action != START && !MonitorState.active.value) {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    /** One timed rollover per local day while the foreground service is alive.
     * This never runs a shell command or fetches new logs. */
    private fun ensureDailyPruning() {
        if (dailyPruneJob?.isActive == true) return
        dailyPruneJob = scope.launch {
            while (isActive) {
                readLock.withLock { rotateDay(System.currentTimeMillis()) }
                runCatching { McpAuditStore.prune(applicationContext) }
                runCatching { IncidentArchiveDevice.store(applicationContext).cleanup() }
                val now = System.currentTimeMillis()
                delay((LogDayPolicy.nextMidnight(now) - now + 1000L).coerceAtLeast(1000L))
            }
        }
    }

    /**
     * The Worker expires the phone route for safety and says after how long. The check runs
     * every minute, but [RelayHeartbeat] decides when it may use the network: well before the
     * route ends, right after a network change, or each minute while the tunnel is not healthy.
     * If Android stops this foreground service, the route eventually expires.
     */
    private fun ensureRelayHeartbeat() {
        watchDefaultNetwork()
        if (relayHeartbeatJob?.isActive == true) return
        relayHeartbeatJob = scope.launch {
            while (isActive) {
                withTimeoutOrNull(RelayHeartbeat.TICK_MS) { relayWake.receive() }
                if (AdbRecoverySettings.manuallyQuit(applicationContext)) break
                if (!getSharedPreferences("mcp_logger", MODE_PRIVATE)
                        .getBoolean("mcp_server_enabled", true)) break
                if (StableMcpRelay.publicMcpUrl(applicationContext) != null &&
                    relayHeartbeat.due(SystemClock.elapsedRealtime(), QuickMcpTunnel.routeRenewedAt,
                        StableMcpRelay.routeTtlMs, QuickMcpTunnel.isEdgeConnected(),
                        screenOpen, networkWatch.available)) {
                    val health = try {
                        QuickMcpTunnel.refreshStableRelay(applicationContext)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        MonitorState.error("Relay heartbeat: " + error.javaClass.simpleName)
                        QuickMcpTunnel.RelayHealth.EDGE_UNAVAILABLE
                    }
                    // Worker registration errors alone do not imply an edge failure.
                    val edgeHealthy = health.edgeHealthy
                    if (relayHeartbeat.onResult(edgeHealthy)) {
                        withContext(Dispatchers.Main.immediate) {
                            // Do not enqueue work behind a user's Stop or Quit.
                            if (!AdbRecoverySettings.manuallyQuit(applicationContext) &&
                                getSharedPreferences("mcp_logger", MODE_PRIVATE)
                                    .getBoolean("mcp_server_enabled", true)) {
                                onStartCommand(Intent(this@LogMonitorService,
                                    LogMonitorService::class.java).apply {
                                    action = TUNNEL_RESTART
                                }, 0, 0)
                            }
                        }
                    }
                }

            }
        }
    }

    // Local analysis is deliberately independent of the MCP route and network.
    // The collector is suspended when not opted in; ordinary coroutine delay
    // does not acquire a wake lock or start a stopped Android service.
    private val incidentScanGate = IncidentScanGate()

    private fun localIncidentEnabled() = IncidentArchiveDevice.periodic(applicationContext) &&
        !quitLifecycle.quitting && !AdbRecoverySettings.manuallyQuit(applicationContext)

    private fun localShellReady() = AdbTransport.isConnected && AdbCoordinator.verified.value

    private fun ensureLocalIncidentMonitoring() {
        if (localIncidentJob?.isActive == true) return
        localIncidentJob = scope.launch {
            IncidentArchiveDevice.changes.collectLatest {
                if (!localIncidentEnabled()) {
                    cancelIncidentAlert()
                    return@collectLatest
                }
                coroutineScope {
                    if (Build.VERSION.SDK_INT >= 29) launch { observeLocalThermal() }
                    launch { LocalHealthMonitor(applicationContext,::localIncidentEnabled,::readLocalHealthShell,::showIncidentAlert).run() }
                    while (isActive && localIncidentEnabled()) {
                        val attempted = scanLocalIncidents()
                        delay(if (attempted) IncidentScanGate.INTERVAL_MS else 60_000L)
                    }
                }
            }
        }
    }

    private suspend fun scanLocalIncidents(): Boolean {
        if (!localIncidentEnabled() || !localShellReady() ||
            MonitorState.active.value || MonitorState.mcpToolsInFlight.value.isNotEmpty() ||
            MonitorState.clearingDeviceLogcat.value || !readLock.tryLock()) return false
        try {
            if (!incidentScanGate.permit(SystemClock.elapsedRealtime(), localIncidentEnabled(),
                localShellReady(), MonitorState.active.value ||
                    MonitorState.mcpToolsInFlight.value.isNotEmpty() || MonitorState.clearingDeviceLogcat.value,
                quitLifecycle.quitting || AdbRecoverySettings.manuallyQuit(applicationContext))) return false
            if (!IncidentArchiveDevice.reserveHeartbeatAttempt(applicationContext,System.currentTimeMillis())) return false
            val generation = resetGate.deviceGeneration()
            val output = withTimeoutOrNull(5_000L) {
                AdbTransport.exec(IncidentScanGate.COMMAND,4_000L).getOrNull()
            } ?: return true
            if (!localIncidentEnabled() || !localShellReady() ||
                MonitorState.clearingDeviceLogcat.value || generation != resetGate.deviceGeneration()) return true
            val rows = LogFoxParser.parseSnapshot(output).rows
            // Refresh only when a real crash/ANR candidate needs attribution and
            // the existing package cache is empty. No extra shell query when healthy.
            if (MonitorState.packageUids.value.isEmpty() && rows.any {
                    it.tag == "AndroidRuntime" || it.tag == "am_anr" ||
                        it.tag == "ActivityManager" || it.tag == "libc"
                }) {
                try {
                    withTimeoutOrNull(4_000L) { refreshInstalledApps(force = false) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Unknown attribution remains unknown.
                }
            }
            if (localIncidentEnabled() && localShellReady() &&
                generation == resetGate.deviceGeneration() && !MonitorState.clearingDeviceLogcat.value) {
                val added = runCatching {
                    IncidentArchiveDevice.capture(applicationContext,rows,MonitorState.packageUids.value,
                        System.currentTimeMillis(),"opt_in_local_crash_scan")
                }.getOrDefault(0)
                if (added > 0) showIncidentAlert()
            }
            return true
        } finally { readLock.unlock() }
    }

    /** Reuse verified local transport only, never connect or contend with a user request. */
    private suspend fun readLocalHealthShell(command:String,timeout:Long):String? {
        if(!localIncidentEnabled()||!localShellReady()||MonitorState.active.value||
            MonitorState.mcpToolsInFlight.value.isNotEmpty()||MonitorState.clearingDeviceLogcat.value||
            !readLock.tryLock())return null
        try {
            if(!localIncidentEnabled()||!localShellReady()||MonitorState.active.value||
                MonitorState.mcpToolsInFlight.value.isNotEmpty()||MonitorState.clearingDeviceLogcat.value)return null
            val value=withTimeoutOrNull(timeout+500L){AdbTransport.exec(command,timeout).getOrNull()}
            return value?.takeIf{localIncidentEnabled()&&localShellReady()}
        } finally { readLock.unlock() }
    }

    @android.annotation.TargetApi(29)
    private suspend fun observeLocalThermal() {
        val power = getSystemService(PowerManager::class.java) ?: return
        val events = Channel<Int>(Channel.CONFLATED)
        val listener = PowerManager.OnThermalStatusChangedListener { status -> events.trySend(status) }
        val registered = runCatching { power.addThermalStatusListener(listener) }.isSuccess
        if (!registered) { events.close(); return }
        try {
            runCatching { events.trySend(power.currentThermalStatus) }
            for (status in events) {
                if (!localIncidentEnabled()) break
                val added = runCatching {
                    IncidentArchiveDevice.captureThermal(applicationContext,status,System.currentTimeMillis())
                }.getOrDefault(0)
                if (added > 0) showIncidentAlert()
            }
        } finally {
            runCatching { power.removeThermalStatusListener(listener) }
            events.close()
        }
    }

    private fun showIncidentAlert() {
        if (!localIncidentEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        runCatching {
            val channel = "logger_incidents"
            manager.createNotificationChannel(NotificationChannel(channel,"Local diagnostic incidents",NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(this,2027,Intent(this,MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(2027,Notification.Builder(this,channel)
                .setSmallIcon(R.drawable.ic_app_notification)
                .setContentTitle("Diagnostic issue detected")
                .setContentText("Private evidence saved. Open Logger to review.")
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(open).setOnlyAlertOnce(true).setAutoCancel(true).build())
        }
    }

    private fun cancelIncidentAlert() {
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(2027) }
    }

    /** Android reports network changes, so nothing has to poll for them. */
    private fun watchDefaultNetwork() {
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!networkWatch.onAvailable(network.networkHandle)) return
                relayHeartbeat.onNetworkChanged()
                scope.launch {
                    delay(RelayHeartbeat.NETWORK_SETTLE_MS)
                    relayWake.trySend(Unit)
                }
            }
            override fun onLost(network: Network) = networkWatch.onLost(network.networkHandle)
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
        }.onSuccess { networkCallback = callback }
            .onFailure { MonitorState.error("Network watch: " + it.javaClass.simpleName) }
    }

    private fun ensureForeground() {
        if (foreground) { ensureLocalIncidentMonitoring(); return }
        val channelId = "logger_monitor"
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(channelId, "MCP ADB local server", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_app_notification)
            .setContentTitle("MCP ADB Logger")
            .setContentText("MCP tunnel active · tap to manage connection")
            .setContentIntent(open)
            .setOngoing(true).build()
        startForeground(2026, notification)
        foreground = true
        MonitorState.foregroundServiceActive.value = true
        ensureLocalIncidentMonitoring()
    }

    /** One explicit Home/Logs refresh; never start a repeating polling loop. */
    private fun startCapture() {
        if (job?.isActive == true || MonitorState.active.value) return
        getSharedPreferences("mcp_logger", MODE_PRIVATE).edit()
            .putBoolean("manual_quit", false).apply()
        job = scope.launch {
            try {
                readOnDemand(LogReadOrigin.MANUAL)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // readOnDemand records the sanitized failure in MonitorState.
            }
        }
    }

    private fun stopCapture() {
        job?.cancel()
        job = null
    }
    override fun onDestroy() {
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        dailyPruneJob?.cancel()
        localIncidentJob?.cancel()
        localIncidentJob = null
        cancelIncidentAlert()
        stopCapture()
        QuickMcpTunnel.stop()
        tunnelJob?.cancel()
        relayHeartbeatJob?.cancel()
        LocalMcpServer.stop()
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        MonitorState.foregroundServiceActive.value = false
        scope.cancel()
        super.onDestroy()
    }
}
